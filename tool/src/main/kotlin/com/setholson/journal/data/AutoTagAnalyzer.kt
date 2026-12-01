package com.setholson.journal.data

import java.util.Locale

/**
 * Specific built-in Journal tags and offline keyword/stem auto-tagging engine.
 * Supports multi-tag selection and matches both built-in presets and user-defined custom tags.
 */
object AutoTagAnalyzer {

    val PRESET_TAGS: List<String> = listOf(
        // Inner state & emotions
        "Grateful",
        "Peaceful",
        "Joyful",
        "Hopeful",
        "Reflective",
        "Focused",
        "Anxious",
        "Stressed",
        "Tired",
        "Frustrated",
        "Lonely",
        // People & relationships
        "Family",
        "Friends",
        "Dating",
        "Service",
        // Faith & spirit
        "Faith",
        "Prayer",
        "Scripture",
        "Church",
        // Life & rhythm
        "Work",
        "School",
        "Goals",
        "Ideas",
        "Growth",
        "Health",
        "Workout",
        "Outdoors",
        "Reading",
        "Music",
        "Travel",
        "Money",
        "Memory",
    )

    private data class TagRule(
        val tag: String,
        val exactWords: Set<String> = emptySet(),
        val prefixes: List<String> = emptyList(),
        val phrases: List<String> = emptyList(),
    )

    private val RULES: List<TagRule> = listOf(
        TagRule(
            tag = "Grateful",
            exactWords = setOf("grateful", "gratitude", "thankful", "blessed", "blessings", "appreciate", "appreciated", "thanks"),
            phrases = listOf("thank god", "so glad", "lucky to have"),
        ),
        TagRule(
            tag = "Peaceful",
            exactWords = setOf("peace", "peaceful", "calm", "serene", "stillness", "quiet", "content", "contentment", "relaxed", "unhurried"),
            phrases = listOf("at ease", "deep breath", "meditated"),
        ),
        TagRule(
            tag = "Joyful",
            exactWords = setOf("joy", "joyful", "happy", "happiness", "laughed", "laughing", "laughter", "delighted", "excited", "thrilled", "wonderful"),
            phrases = listOf("great day", "best day", "so fun", "had a blast"),
        ),
        TagRule(
            tag = "Hopeful",
            exactWords = setOf("hope", "hopeful", "optimistic", "encouraged", "looking", "future"),
            phrases = listOf("looking forward", "things will", "better days", "new chapter"),
        ),
        TagRule(
            tag = "Reflective",
            exactWords = setOf("reflect", "reflecting", "reflection", "realized", "realize", "ponder", "pondering", "lesson", "perspective", "thinking", "thought"),
            phrases = listOf("looking back", "made me think", "been thinking"),
        ),
        TagRule(
            tag = "Focused",
            exactWords = setOf("focused", "focus", "productive", "discipline", "disciplined", "deep", "locked", "finished", "accomplished", "momentum"),
            phrases = listOf("got a lot done", "in the zone", "stayed on track"),
        ),
        TagRule(
            tag = "Anxious",
            exactWords = setOf("anxious", "anxiety", "worried", "worry", "worrying", "nervous", "uneasy", "dread", "panic", "overthinking"),
            phrases = listOf("on edge", "can't stop thinking", "freaking out"),
        ),
        TagRule(
            tag = "Stressed",
            exactWords = setOf("stressed", "stress", "stressful", "overwhelmed", "overwhelming", "pressure", "burnout", "burned", "swamped", "hectic"),
            phrases = listOf("too much to do", "falling behind"),
        ),
        TagRule(
            tag = "Tired",
            exactWords = setOf("tired", "exhausted", "sleepy", "fatigued", "drained", "insomnia", "nap", "sleep", "slept", "weary"),
            phrases = listOf("no energy", "up late", "didn't sleep"),
        ),
        TagRule(
            tag = "Frustrated",
            exactWords = setOf("frustrated", "frustrating", "annoyed", "annoying", "angry", "mad", "irritated", "upset", "disappointed", "stuck"),
            phrases = listOf("fed up", "so annoyed"),
        ),
        TagRule(
            tag = "Lonely",
            exactWords = setOf("lonely", "loneliness", "alone", "isolated", "homesick", "missing"),
            phrases = listOf("feel alone", "miss everyone"),
        ),
        TagRule(
            tag = "Family",
            exactWords = setOf("family", "mom", "mother", "dad", "father", "brother", "sister", "parents", "grandma", "grandpa", "aunt", "uncle", "cousin", "siblings", "nephew", "niece", "home"),
            phrases = listOf("called mom", "called dad", "family dinner"),
        ),
        TagRule(
            tag = "Friends",
            exactWords = setOf("friend", "friends", "buddy", "roommate", "roommates", "hangout", "hung", "crew"),
            phrases = listOf("hung out", "caught up with", "good talk"),
        ),
        TagRule(
            tag = "Dating",
            exactWords = setOf("date", "dating", "girlfriend", "boyfriend", "crush", "romance", "romantic", "relationship", "hinge", "mutual"),
            phrases = listOf("first date", "went on a date", "asked her out", "asked him out"),
        ),
        TagRule(
            tag = "Service",
            exactWords = setOf("serve", "served", "service", "volunteer", "volunteered", "helped", "helping", "ministering", "kindness", "donate"),
            phrases = listOf("helped out", "reached out"),
        ),
        TagRule(
            tag = "Faith",
            exactWords = setOf("faith", "god", "jesus", "christ", "spirit", "spiritual", "testimony", "temple", "gospel", "heavenly", "covenant", "grace", "repentance"),
            phrases = listOf("felt the spirit", "heavenly father", "trust in god"),
        ),
        TagRule(
            tag = "Prayer",
            exactWords = setOf("pray", "prayed", "praying", "prayer", "prayers", "fasting", "fasted"),
            phrases = listOf("said a prayer", "answered prayer"),
        ),
        TagRule(
            tag = "Scripture",
            exactWords = setOf("scripture", "scriptures", "nephi", "alma", "moroni", "mosiah", "ether", "helaman", "bible", "psalm", "psalms", "gospel", "verse", "conference"),
            phrases = listOf("book of mormon", "come follow me", "old testament", "new testament", "doctrine and covenants", "general conference"),
        ),
        TagRule(
            tag = "Church",
            exactWords = setOf("church", "sacrament", "ward", "bishop", "quorum", "sunday", "sabbath", "calling", "mission", "missionary"),
            phrases = listOf("sunday school", "elders quorum", "relief society"),
        ),
        TagRule(
            tag = "Work",
            exactWords = setOf("work", "working", "worked", "job", "office", "meeting", "meetings", "boss", "coworker", "coworkers", "client", "project", "deadline", "career", "interview", "shift"),
            phrases = listOf("at work", "work day"),
        ),
        TagRule(
            tag = "School",
            exactWords = setOf("school", "class", "classes", "exam", "test", "quiz", "homework", "assignment", "professor", "lecture", "study", "studied", "studying", "college", "semester", "grade", "grades"),
            phrases = listOf("final exam", "study group"),
        ),
        TagRule(
            tag = "Goals",
            exactWords = setOf("goal", "goals", "plan", "planning", "habit", "habits", "routine", "resolution", "milestone", "target", "priority", "priorities"),
            phrases = listOf("want to build", "next week", "this month"),
        ),
        TagRule(
            tag = "Ideas",
            exactWords = setOf("idea", "ideas", "brainstorm", "invent", "build", "building", "design", "sketch", "concept", "creative", "project", "app", "write"),
            phrases = listOf("what if", "had an idea", "note to self"),
        ),
        TagRule(
            tag = "Growth",
            exactWords = setOf("growth", "grow", "growing", "improve", "improving", "improved", "better", "learned", "learning", "mistake", "patience", "courage", "humble", "change"),
            phrases = listOf("getting better", "proud of myself", "stepping out"),
        ),
        TagRule(
            tag = "Health",
            exactWords = setOf("health", "healthy", "doctor", "sick", "cold", "flu", "headache", "diet", "nutrition", "water", "hydrated", "medicine", "therapy", "mental"),
            phrases = listOf("feeling sick", "eating well", "taking care"),
        ),
        TagRule(
            tag = "Workout",
            exactWords = setOf("workout", "gym", "lift", "lifting", "lifted", "weights", "run", "ran", "running", "jog", "cardio", "pushups", "swim", "swam", "bike", "biked", "cycling", "exercise", "exercised", "stretch", "yoga", "pickleball", "basketball", "soccer"),
            phrases = listOf("went for a run", "hit the gym", "worked out"),
        ),
        TagRule(
            tag = "Outdoors",
            exactWords = setOf("outdoors", "outside", "hike", "hiked", "hiking", "trail", "mountain", "mountains", "park", "sunset", "sunrise", "forest", "trees", "lake", "river", "camp", "camping", "beach", "snow", "walk", "walked", "nature"),
            phrases = listOf("fresh air", "went on a walk", "went for a walk"),
        ),
        TagRule(
            tag = "Reading",
            exactWords = setOf("read", "reading", "book", "books", "chapter", "novel", "author", "pages", "audiobook", "library", "article", "essay"),
            phrases = listOf("finished reading", "good book"),
        ),
        TagRule(
            tag = "Music",
            exactWords = setOf("music", "song", "songs", "album", "guitar", "piano", "concert", "playlist", "singing", "sang", "hymn", "hymns", "band"),
            phrases = listOf("listening to", "played piano", "played guitar"),
        ),
        TagRule(
            tag = "Travel",
            exactWords = setOf("travel", "traveling", "trip", "flight", "airport", "drive", "drove", "roadtrip", "hotel", "vacation", "visit", "visiting", "visited"),
            phrases = listOf("road trip", "flew to", "drove to"),
        ),
        TagRule(
            tag = "Money",
            exactWords = setOf("money", "budget", "budgeting", "rent", "bills", "savings", "saved", "invest", "investing", "paycheck", "debt", "expense", "expenses", "tithing", "financial"),
            phrases = listOf("paid off", "saving up"),
        ),
        TagRule(
            tag = "Memory",
            exactWords = setOf("memory", "memories", "childhood", "remember", "remembered", "nostalgia", "nostalgic", "anniversary", "birthday", "years"),
            phrases = listOf("years ago", "used to", "back when", "never forget"),
        ),
    )

    private val WORD_REGEX = Regex("[a-z0-9']+")

    /**
     * Merges user custom tags and built-in presets into a deduplicated display list,
     * placing user custom tags first so personal categories are always 1 tap away.
     */
    fun allAvailableTags(customTags: List<String>): List<String> {
        val seen = LinkedHashSet<String>()
        val result = mutableListOf<String>()
        fun addNormalized(raw: String) {
            val clean = normalizeTagLabel(raw)
            if (clean.isNotEmpty() && seen.add(clean.lowercase(Locale.US))) {
                result.add(clean)
            }
        }
        customTags.forEach(::addNormalized)
        PRESET_TAGS.forEach(::addNormalized)
        return result
    }

    fun normalizeTagLabel(raw: String): String =
        raw.trim().trimStart('#').replace(Regex("\\s+"), " ")

    /**
     * Analyzes freeform journal text (title + body) and returns up to [maxTags] matching tags
     * ranked by relevance, checking both built-in rules and any user custom tags.
     */
    fun detectTags(
        text: String,
        customTags: List<String> = emptyList(),
        maxTags: Int = 5,
    ): List<String> {
        val trimmed = text.trim()
        if (trimmed.length < 4) return emptyList()

        val lowered = trimmed.lowercase(Locale.US)
        val tokens = WORD_REGEX.findAll(lowered).map { it.value }.toList()
        if (tokens.isEmpty()) return emptyList()
        val tokenCounts = tokens.groupingBy { it }.eachCount()

        val scores = LinkedHashMap<String, Int>()

        // 1. Match user custom tags (case-insensitive whole word or phrase match)
        for (rawCustom in customTags) {
            val clean = normalizeTagLabel(rawCustom)
            if (clean.length < 2) continue
            val customLower = clean.lowercase(Locale.US)
            val hit = if (' ' in customLower) {
                containsPhrase(lowered, customLower)
            } else {
                tokenCounts.containsKey(customLower) ||
                    (customLower.length >= 4 && tokenCounts.keys.any { it.startsWith(customLower) })
            }
            if (hit) {
                scores[clean] = (scores[clean] ?: 0) + 3
            }
        }

        // 2. Match curated preset rules
        for (rule in RULES) {
            var score = 0
            for (word in rule.exactWords) {
                val count = tokenCounts[word] ?: 0
                if (count > 0) score += count.coerceAtMost(3)
            }
            for (prefix in rule.prefixes) {
                if (tokenCounts.keys.any { it.startsWith(prefix) }) score += 1
            }
            for (phrase in rule.phrases) {
                if (containsPhrase(lowered, phrase)) score += 2
            }
            if (score > 0) {
                val existingKey = scores.keys.firstOrNull { it.equals(rule.tag, ignoreCase = true) }
                val key = existingKey ?: rule.tag
                scores[key] = (scores[key] ?: 0) + score
            }
        }

        return scores.entries
            .sortedByDescending { it.value }
            .take(maxTags)
            .map { it.key }
    }

    private fun containsPhrase(loweredText: String, phrase: String): Boolean {
        var idx = loweredText.indexOf(phrase)
        while (idx >= 0) {
            val beforeOk = idx == 0 || !loweredText[idx - 1].isLetterOrDigit()
            val afterIdx = idx + phrase.length
            val afterOk = afterIdx >= loweredText.length || !loweredText[afterIdx].isLetterOrDigit()
            if (beforeOk && afterOk) return true
            idx = loweredText.indexOf(phrase, idx + 1)
        }
        return false
    }
}
