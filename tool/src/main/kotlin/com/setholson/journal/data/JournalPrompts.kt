package com.setholson.journal.data

import kotlin.math.abs
import kotlin.random.Random

data class JournalPrompt(
    val category: String,
    val text: String,
)

/**
 * Curated offline daily reflection prompts across gratitude, memories, purpose, growth, and evening review.
 */
object JournalPrompts {

    val ALL: List<JournalPrompt> = listOf(
        // Gratitude
        JournalPrompt("Gratitude", "What small, ordinary moment today are you quietly grateful for?"),
        JournalPrompt("Gratitude", "Who made your day lighter recently, and what did they do?"),
        JournalPrompt("Gratitude", "What is something you have today that you once prayed or hoped for?"),
        JournalPrompt("Gratitude", "Name three quiet comforts around you right now."),
        JournalPrompt("Gratitude", "What hard experience from the past are you now thankful you walked through?"),
        JournalPrompt("Gratitude", "What beauty did you notice in nature or your surroundings today?"),
        JournalPrompt("Gratitude", "Which habit or skill are you glad you built?"),
        JournalPrompt("Gratitude", "What unexpected kindness crossed your path this week?"),

        // Evening Review
        JournalPrompt("Evening", "What went well today, and what would you approach differently tomorrow?"),
        JournalPrompt("Evening", "When did you feel most present and alive today?"),
        JournalPrompt("Evening", "What drained your energy today, and what restored it?"),
        JournalPrompt("Evening", "What is one thought or worry you can set down before sleeping tonight?"),
        JournalPrompt("Evening", "If today were a chapter in a book, what would you title it?"),
        JournalPrompt("Evening", "What did you learn today—about the world, someone else, or yourself?"),
        JournalPrompt("Evening", "Did you keep the promises you made to yourself today?"),
        JournalPrompt("Evening", "What moment from today do you want to remember five years from now?"),

        // Purpose & Faith
        JournalPrompt("Purpose", "Where did you feel peace, clarity, or spiritual prompting recently?"),
        JournalPrompt("Purpose", "How can you serve or encourage someone quietly this week?"),
        JournalPrompt("Purpose", "What principle or value guided a decision you made recently?"),
        JournalPrompt("Purpose", "What are you currently trusting God or patience with, even without seeing the full path?"),
        JournalPrompt("Purpose", "What does a meaningful, unhurried life look like to you right now?"),
        JournalPrompt("Purpose", "Which distraction has been pulling you away from what matters most?"),
        JournalPrompt("Purpose", "What prayer, scripture, or quiet thought has stayed on your mind lately?"),
        JournalPrompt("Purpose", "How have you changed for the better over the last twelve months?"),

        // Memories & Story
        JournalPrompt("Memories", "Write down a favorite childhood memory before any details fade."),
        JournalPrompt("Memories", "Describe a place that feels like home to you—what does it smell, sound, and look like?"),
        JournalPrompt("Memories", "What conversation from the past month still echoes in your mind?"),
        JournalPrompt("Memories", "Tell the story of a turning point that quietly reshaped your life."),
        JournalPrompt("Memories", "Who is someone you admire deeply, and what specific memory captures who they are?"),
        JournalPrompt("Memories", "What did this season of life look like one year ago compared to today?"),
        JournalPrompt("Memories", "What song, smell, or weather immediately brings back a specific memory?"),
        JournalPrompt("Memories", "Write a short note to your future self opening this entry three years from today."),

        // Growth & Clarity
        JournalPrompt("Growth", "What is one difficult thing you've been putting off that would bring relief once started?"),
        JournalPrompt("Growth", "What belief or assumption have you recently reconsidered?"),
        JournalPrompt("Growth", "Where in your life do you need more patience right now?"),
        JournalPrompt("Growth", "What boundary would protect your peace and focus this week?"),
        JournalPrompt("Growth", "What mistake taught you something genuinely useful recently?"),
        JournalPrompt("Growth", "If you had two completely unscheduled hours tomorrow, how would you spend them?"),
        JournalPrompt("Growth", "What is one small discipline that would compound meaningfully over the next 90 days?"),
        JournalPrompt("Growth", "What advice would you give a close friend facing the exact week you just had?"),

        // Presence & Circumstances
        JournalPrompt("Presence", "Describe right now in detail: where you are, the weather, the light, and how you feel."),
        JournalPrompt("Presence", "What is occupying the most space in your mind today?"),
        JournalPrompt("Presence", "What are you looking forward to in the coming weeks?"),
        JournalPrompt("Presence", "Who haven't you checked in on in a while who would love to hear from you?"),
        JournalPrompt("Presence", "What book, talk, or idea has challenged or inspired you lately?"),
        JournalPrompt("Presence", "What made you laugh or genuinely smile recently?"),
        JournalPrompt("Presence", "How is your body, mind, and spirit feeling today—honestly?"),
        JournalPrompt("Presence", "What is one simple thing you want to protect in your daily routine?"),
    )

    fun promptForDate(year: Int, month: Int, dayOfMonth: Int): JournalPrompt {
        val seed = abs(year * 372 + month * 31 + dayOfMonth)
        return ALL[seed % ALL.size]
    }

    fun randomPrompt(excluding: JournalPrompt? = null): JournalPrompt {
        val candidates = if (excluding != null && ALL.size > 1) {
            ALL.filterNot { it.text == excluding.text }
        } else {
            ALL
        }
        return candidates[Random.nextInt(candidates.size)]
    }
}
