package net.minipod.android.presentation.mp

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.minipod.android.domain.models.AudioPost
import net.minipod.android.presentation.feed.ClipSort
import java.util.Locale

// The Topics and Time pills. A topic matches a clip's hashtags; only a clip with none is matched
// by the words in its title and description. Mirrors iOS MPFeedFilters.swift.

data class MPClipFilters(
    val topics: List<String> = emptyList(),
    val subtopics: Map<String, List<String>> = emptyMap(),
    val languages: List<String> = emptyList(),
    val range: Range = Range.Any
) {
    enum class Range(val title: String, val seconds: Long?) {
        Any("Any time", null), Day("Last 24 hours", 24 * 3600L), Week("Last 7 days", 7 * 24 * 3600L)
    }

    val isTopicsDefault get() = topics.isEmpty() && languages.isEmpty()

    /** "Topics", "Sports · Football", "2 topics · 1 lang": short, so all three pills fit. */
    val topicsLabel: String
        get() {
            var label = when (topics.size) {
                0 -> "Topics"
                1 -> subtopics[topics[0]].orEmpty().let { if (it.isEmpty()) topics[0] else topics[0] + " · " + it.joinToString(", ") }
                else -> "${topics.size} topics"
            }
            if (languages.isNotEmpty()) label += " · ${languages.size} lang"
            return if (label.length > 18) label.take(17) + "…" else label
        }

    fun matches(post: AudioPost, now: Long = System.currentTimeMillis() / 1000): Boolean {
        range.seconds?.let { if (post.timestamp < now - it) return false }
        // Picking the News topic is asking for news, so then the older ones show too.
        if ("News" !in topics && isOldNews(post, now)) return false
        if (languages.isNotEmpty() && MPLanguage.code(post) !in languages) return false
        if (topics.isEmpty()) return true
        val words = words(post)
        return topics.any { topic ->
            val subs = subtopics[topic].orEmpty()
            val terms = subs.ifEmpty { listOf(topic) + topicList.firstOrNull { it.first == topic }?.second.orEmpty() }
            terms.any { term -> terms(term).any { it in words } }
        }
    }

    companion object {
        val topicList = listOf(
            "News" to listOf("Local", "World", "Politics", "Business"),
            "Sports" to listOf("Football", "Basketball", "Running", "Boxing"),
            "Science" to listOf("Nature", "Space", "Health"),
            "Tech" to listOf("AI", "Phones", "Bitcoin"),
            "Culture" to listOf("Food", "Travel", "Books", "History"),
            "Faith" to listOf("Islam", "Christianity"),
            "Learning" to listOf("Languages", "Explainers")
        )

        private val keywords: Map<String, List<String>> = mapOf(
            "News" to "news breaking headlines radio crime worldnews",
            "Local" to "local community city",
            "World" to "world international global",
            "Politics" to "politics election government governance democracy parliament policy law",
            "Sports" to "sport sports",
            "Football" to "football soccer premierleague",
            "Basketball" to "basketball nba",
            "Running" to "running marathon run",
            "Boxing" to "boxing ufc mma",
            "Science" to "science research physics chemistry biology geology math materials engineering electricity metals measurement",
            "Nature" to "nature wildlife climate weather ocean water volcanoes agriculture farming",
            "Space" to "space nasa astronomy",
            "Health" to "health medicine fitness wellness",
            "Tech" to "tech technology software computing internet networks semiconductors cryptography nostr security gps unicode",
            "AI" to "ai llm chatgpt claude",
            "Phones" to "phone phones iphone android",
            "Bitcoin" to "bitcoin btc lightning sats",
            "Culture" to "culture art film architecture craft chess",
            "Food" to "food cooking recipe coffee cheese",
            "Travel" to "travel trip aviation passports maps navigation rail transport",
            "Books" to "books book reading",
            "Faith" to "faith quran bible prayer religion",
            "Islam" to "islam quran muslim ramadan",
            "Christianity" to "christian christianity bible church",
            "Business" to "business economy economics markets finance trade retail shipping logistics manufacturing pricing property smallbusiness franchising cashflow",
            "History" to "history ancient historical archaeology",
            "Learning" to "learn learning education explainer productivity careers personaldevelopment psychology habits",
            "Languages" to "language languages linguistics writing arabic",
            "Explainers" to "explainer explained"
        ).mapValues { it.value.split(' ') }

        /**
         * News leaves the feeds after a week. It isn't deleted: it stays on profiles, in search, in
         * Saved and behind its link. Only the poster's own hashtags make a clip news.
         */
        const val NEWS_DAYS = 7
        private val newsHashtags = setOf("news", "breaking", "breakingnews", "worldnews", "localnews", "headlines")

        fun isNews(hashtags: List<String>) = hashtags.any { it in newsHashtags }

        fun isOldNews(post: AudioPost, now: Long = System.currentTimeMillis() / 1000): Boolean =
            post.timestamp < now - NEWS_DAYS * 24 * 3600 && isNews(hashtags(post))

        private fun hashtags(post: AudioPost): List<String> =
            post.tags.map { it.lowercase().trim('#') } + MPHashtags.inText(post.title + " " + post.description)

        private fun terms(name: String) = listOf(name.lowercase()) + keywords[name].orEmpty()

        private val notWord = Regex("[^\\p{L}\\p{N}-]+")

        private fun words(post: AudioPost): Set<String> {
            val tags = hashtags(post)
            // The hashtags are the poster's own answer to "what is this about?", so they decide.
            if (tags.isNotEmpty()) return tags.toSet()
            return (post.title + " " + post.description).lowercase().split(notWord).filter { it.isNotEmpty() }.toSet()
        }
    }
}

/** Hashtags as written by people: cleaned up, lowercase, without the "#". */
object MPHashtags {
    /** More per clip looks like spam, and several relays drop such notes. */
    const val LIMIT = 6
    private val notTag = Regex("[^\\p{L}\\p{N}_-]+")
    private val space = Regex("\\s+")

    fun parse(text: String): List<String> =
        text.lowercase().split(notTag).map { it.trim('-', '_') }.filter { it.isNotEmpty() && it.length <= 30 }

    /** The #hashtags inside a sentence. */
    fun inText(text: String): List<String> =
        text.lowercase().split(space).filter { it.startsWith("#") && it.length > 1 }.mapNotNull { parse(it).firstOrNull() }
}

/**
 * A clip's language: the one it declares (NIP-32 `l` tag), otherwise the one its text is written
 * in, when that can be told reliably. Worked out on the phone; nothing is sent anywhere.
 */
object MPLanguage {
    val main = listOf("en" to "English", "ar" to "العربية", "es" to "Español", "zh" to "中文")
    val more = listOf(
        "hi" to "हिन्दी", "fr" to "Français", "pt" to "Português", "ru" to "Русский", "ur" to "اردو",
        "de" to "Deutsch", "ja" to "日本語", "tr" to "Türkçe", "sw" to "Kiswahili"
    )

    /** The language the person records in: their last choice, or the phone's. */
    var spoken: String
        get() = MPStore.prefs.getString("language", null) ?: phone
        set(value) { MPStore.prefs.edit().putString("language", value).apply() }

    private val phone: String get() = Locale.getDefault().language.lowercase().takeIf { it.length == 2 } ?: "en"

    val spokenChoices: List<Pair<String, String>>
        get() {
            val all = (main + more).toMutableList()
            for (code in listOf(phone, spoken)) if (all.none { it.first == code }) all += code to name(code)
            return all
        }

    fun name(code: String): String =
        (main + more).firstOrNull { it.first == code }?.second
            ?: Locale(code).let { it.getDisplayLanguage(it) }.replaceFirstChar { c -> c.uppercase() }.ifEmpty { code.uppercase() }

    private val cache = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun code(post: AudioPost): String? = cache.getOrPut(post.id) {
        post.nostrEvent?.tags?.firstOrNull { it.size >= 2 && it[0] == "l" && it[1].length == 2 }?.get(1)?.lowercase()
            ?: detect(post.title + " " + post.description)
    }.ifEmpty { null }

    private val common = mapOf(
        "en" to "the and is of to in that for with on are was this you it what how",
        "es" to "el los las que de en y por para con una es como del más está",
        "fr" to "le les des est et que dans pour une avec sur pas qui du nous vous",
        "pt" to "os que não uma para com é do da em como mais por está você dos",
        "de" to "der die das und ist nicht ein eine mit für auf den von wie ich zu",
        "tr" to "ve bir bu için ile da de çok ne gibi daha olarak var değil",
        "sw" to "ya wa na kwa ni katika la za hii kuwa habari sana"
    ).mapValues { it.value.split(' ').toSet() }

    private fun detect(text: String): String {
        if (text.trim().length < 12) return ""
        val letters = text.filter { it.isLetter() }
        if (letters.isEmpty()) return ""
        fun share(test: (Char) -> Boolean) = letters.count(test) / letters.length.toFloat()
        if (share { it in '぀'..'ヿ' } > 0.15f) return "ja"
        if (share { it in '一'..'鿿' } > 0.3f) return "zh"
        if (share { it in '가'..'힯' } > 0.3f) return "ko"
        if (share { it in '؀'..'ۿ' } > 0.4f) {
            // Letters Urdu uses and Arabic doesn't.
            return if (letters.count { it in "ٹڈڑںےھ" } >= 2) "ur" else if (letters.count { it in "پچژگ" } >= 3) "fa" else "ar"
        }
        if (share { it in 'ऀ'..'ॿ' } > 0.4f) return "hi"
        if (share { it in 'Ѐ'..'ӿ' } > 0.4f) return "ru"
        val words = text.lowercase().split(Regex("[^\\p{L}]+")).filter { it.isNotEmpty() }
        val scores = common.map { (code, set) -> code to words.count { it in set } }.sortedByDescending { it.second }
        val (best, second) = scores[0] to scores[1]
        return if (best.second >= 2 && best.second > second.second) best.first else ""
    }
}

// region Menus

@Composable
fun MPSectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(text.uppercase(), style = MPFont.section, color = LocalMPPalette.current.secondaryText, modifier = modifier.semantics { heading() })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MPTopicsMenu(filters: MPClipFilters, modifier: Modifier = Modifier, onChange: (MPClipFilters) -> Unit) {
    val palette = LocalMPPalette.current
    var openTopic by remember { mutableStateOf<String?>(null) }
    var moreLanguages by remember { mutableStateOf(false) }
    Column(
        modifier.fillMaxWidth().heightIn(max = 560.dp)
            .mpGlass(RoundedCornerShape(22.dp), floating = true)
            .verticalScroll(rememberScrollState())
            .padding(14.dp).animateContentSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(Modifier.fillMaxWidth().heightIn(min = 24.dp), verticalAlignment = Alignment.CenterVertically) {
            MPSectionLabel("Topics")
            Spacer(Modifier.weight(1f))
            if (filters.topics.isNotEmpty()) Text(
                "Clear", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = palette.text,
                modifier = Modifier.mpTap { openTopic = null; onChange(filters.copy(topics = emptyList(), subtopics = emptyMap())) }.padding(4.dp)
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            MPClipFilters.topicList.forEach { (name, _) ->
                val on = name in filters.topics
                val subs = filters.subtopics[name].orEmpty()
                MPChip(
                    if (subs.isEmpty()) name else "$name · ${subs.size}", on, height = 40.dp, fontSize = 15f,
                    trailing = {
                        Icon(
                            Icons.Outlined.KeyboardArrowDown, null, tint = if (on) palette.onAccent else palette.text,
                            modifier = Modifier.size(16.dp).rotate(if (openTopic == name) 180f else 0f)
                        )
                    }
                ) {
                    // Tapping picks it and opens its sub-topics; tapping again closes it.
                    if (on && openTopic == name) {
                        openTopic = null
                        onChange(filters.copy(topics = filters.topics - name, subtopics = filters.subtopics - name))
                    } else {
                        openTopic = name
                        if (!on) onChange(filters.copy(topics = filters.topics + name))
                    }
                }
            }
        }
        AnimatedVisibility(openTopic != null) {
            val open = openTopic ?: return@AnimatedVisibility
            val all = MPClipFilters.topicList.firstOrNull { it.first == open }?.second.orEmpty()
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(palette.glassSelected).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("In $open", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = palette.secondaryText)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    all.forEach { sub ->
                        val picked = filters.subtopics[open].orEmpty()
                        MPChip(sub, sub in picked) {
                            val next = if (sub in picked) picked - sub else picked + sub
                            onChange(filters.copy(subtopics = filters.subtopics + (open to next), topics = (filters.topics + open).distinct()))
                        }
                    }
                }
            }
        }
        MPDivider()
        MPSectionLabel("Language")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            MPChip("Any", filters.languages.isEmpty()) { onChange(filters.copy(languages = emptyList())) }
            (MPLanguage.main + if (moreLanguages) MPLanguage.more else emptyList()).forEach { (code, name) ->
                val on = code in filters.languages
                MPChip(name, on) { onChange(filters.copy(languages = if (on) filters.languages - code else filters.languages + code)) }
            }
            MPChip(if (moreLanguages) "Fewer" else "More…", false) { moreLanguages = !moreLanguages }
        }
    }
}

@Composable
fun MPTimeMenu(sort: ClipSort, range: MPClipFilters.Range, modifier: Modifier = Modifier, onSort: (ClipSort) -> Unit, onRange: (MPClipFilters.Range) -> Unit) {
    Column(modifier.width(230.dp).mpGlass(RoundedCornerShape(22.dp), floating = true).padding(6.dp)) {
        MPSectionLabel("Sort", Modifier.padding(start = 12.dp, top = 8.dp, bottom = 2.dp))
        ClipSort.entries.forEach { TimeRow(it.title, sort == it) { onSort(it) } }
        MPDivider(Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
        MPSectionLabel("From", Modifier.padding(start = 12.dp, top = 6.dp, bottom = 2.dp))
        MPClipFilters.Range.entries.forEach { TimeRow(it.title, range == it) { onRange(it) } }
    }
}

@Composable
private fun TimeRow(title: String, checked: Boolean, onClick: () -> Unit) {
    val palette = LocalMPPalette.current
    Row(
        Modifier.fillMaxWidth().heightIn(min = 46.dp).semantics { selected = checked }.mpTap(onClick = onClick).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, fontSize = 16.sp, color = palette.text, modifier = Modifier.weight(1f))
        if (checked) Icon(Icons.Outlined.Check, null, tint = palette.accent, modifier = Modifier.size(18.dp))
    }
}

// endregion
