package com.lagradost.quicknovel.ui.result

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.chip.ChipGroup
import com.lagradost.quicknovel.CommonActivity.showToast
import com.lagradost.quicknovel.R
import com.lagradost.quicknovel.ReadActivityViewModel
import com.lagradost.quicknovel.mvvm.AniListApi
import com.lagradost.quicknovel.mvvm.AnimeCharacterHelper
import com.lagradost.quicknovel.mvvm.BookCharacterConfig
import com.lagradost.quicknovel.mvvm.CharacterStore
import com.lagradost.quicknovel.mvvm.LocalCharacterSource
import com.lagradost.quicknovel.mvvm.SeriesInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class CharacterSourcesBottomSheet : BottomSheetDialogFragment() {

    private enum class Mode { ADDED, SEARCH }

    /**
     * wikiIds == null  -> goes through the search box (AniList)
     * wikiIds != null  -> fixed list of local JSON presets, no typing needed
     */
    private enum class Category(
        val chipId: Int,
        val hint: String,
        val wikiIds: Set<Int>?
    ) {
        NONE(-10,"",null),
        ANIME(R.id.cat_anime, "Search anime / manga", null),
        MARVEL(R.id.cat_marvel, "", setOf(-1)),
        DC(R.id.cat_dc, "", setOf(-3)),
        GOT(R.id.cat_got, "", setOf(-4)),
        POKEDEX(R.id.cat_pokedex, "", setOf(-5))
    }

    private val readViewModel: ReadActivityViewModel by activityViewModels()
    private lateinit var bookKey: String
    private var bookTitle: String? = null
    private lateinit var config: BookCharacterConfig
    private val rowsAdapter = SourceRowAdapter()

    private var mode = Mode.ADDED
    private var category = Category.ANIME
    private var seriesResults = emptyList<SeriesInfo>()

    private lateinit var progress: View
    private lateinit var emptyText: TextView
    private lateinit var input: EditText
    private lateinit var chips: ChipGroup

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        bookKey = requireArguments().getString(ARG_BOOK_KEY)!!
        bookTitle = requireArguments().getString(ARG_TITLE)
        config = CharacterStore.loadConfig(requireContext(), bookKey)
        savedInstanceState?.getString(STATE_CATEGORY)?.let { name ->
            category = Category.values().firstOrNull { it.name == name } ?: Category.NONE
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_CATEGORY, category.name)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.dialog_character_sources, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val group = view.findViewById<MaterialButtonToggleGroup>(R.id.mode_group)
        input = view.findViewById(R.id.search_input)
        chips = view.findViewById(R.id.category_chips)
        progress = view.findViewById(R.id.progress)
        emptyText = view.findViewById(R.id.empty_text)

        view.findViewById<RecyclerView>(R.id.source_list).apply {
            layoutManager = LinearLayoutManager(context)
            adapter = rowsAdapter
        }

        // select the chip BEFORE attaching the listener so it doesn't trigger a search
        chips.check(category.chipId)

        group.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            mode = if (id == R.id.mode_search) Mode.SEARCH else Mode.ADDED
            updateControls()
            if (mode == Mode.SEARCH) search(input.text.toString().trim())
            render()
        }

        chips.setOnCheckedStateChangeListener { _, checkedIds ->
            val id = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            category = Category.values().firstOrNull { it.chipId == id }
                ?: return@setOnCheckedStateChangeListener
            seriesResults = emptyList()
            updateControls()
            search(input.text.toString().trim())   // preset categories list instantly, anime needs a query
            render()
        }

        input.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                search(v.text.toString().trim())
                true
            } else false
        }

        val firstTime = config.series.isEmpty()
        group.check(if (firstTime) R.id.mode_search else R.id.mode_added)
        if (firstTime && category == Category.ANIME && !bookTitle.isNullOrBlank()) {
            input.setText(bookTitle)   // pre-fill with the novel's title
            search(bookTitle!!)
        }

        view.findViewById<MaterialButton>(R.id.save_sources).setOnClickListener { save() }
    }

    /** Chips only make sense while searching; the text box only for the anime category. */
    private fun updateControls() {
        chips.isVisible = mode == Mode.SEARCH
        input.isVisible = mode == Mode.SEARCH && category.wikiIds == null
        input.hint = category.hint.ifEmpty { "Search" }
    }

    private fun search(q: String) {
        if (mode != Mode.SEARCH) return

        // Fixed preset lists: no network, no query needed.
        category.wikiIds?.let { ids ->
            seriesResults = LocalCharacterSource.seriesFor(ids)
            render()
            return
        }

        if (q.isEmpty()) return
        progress.isVisible = true
        val cat = category
        viewLifecycleOwner.lifecycleScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) { AniListApi.searchSeries(q) }
            }
            progress.isVisible = false
            if (cat != category) return@launch   // user switched category while we were loading
            result.onSuccess {
                seriesResults = it
                render()
            }.onFailure { showToast(it.message ?: "Search failed") }
        }
    }

    private fun rows(): List<SourceRow> = when (mode) {
        Mode.ADDED -> config.series.map { s ->
            SourceRow("s${s.id}", s.title, s.format, s.cover, "Remove", true) {
                config.series.remove(s)
                render()
            }
        }
        Mode.SEARCH -> seriesResults.map { s ->
            val added = config.series.any { it.id == s.id }
            SourceRow(
                "s${s.id}", s.title, s.format, s.cover,
                if (added) "Added" else "Add", !added
            ) {
                config.series.add(s)
                render()
            }
        }
    }

    private fun render() {
        val r = rows()
        rowsAdapter.submit(r)
        emptyText.isVisible = r.isEmpty()
        emptyText.text = when {
            mode == Mode.ADDED -> "No series added yet. Use Search series to add one."
            category.wikiIds != null -> "Nothing available in this category."
            else -> "Search above to find a series."
        }
    }

    private fun save() {
        progress.isVisible = true
        val ctx = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    CharacterStore.saveConfig(ctx, bookKey, config)
                    // loads newly added series; throws if AniList or a local JSON fails
                    AnimeCharacterHelper.load(ctx, bookKey, force = true, strict = true)
                }
            }
            progress.isVisible = false
            result.onSuccess {
                showToast("Saved")
                readViewModel.reloadChapter()
                if (config.series.isNotEmpty()) readViewModel.highlightCharacters = true
                dismiss()
            }.onFailure { showToast("Couldn't load characters: ${it.message}") }
        }
    }

    companion object {
        private const val ARG_BOOK_KEY = "book_key"
        private const val ARG_TITLE = "book_title"
        private const val STATE_CATEGORY = "category"

        fun newInstance(bookKey: String, title: String?) =
            CharacterSourcesBottomSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_BOOK_KEY, bookKey)
                    putString(ARG_TITLE, title)
                }
            }
    }
}