package app.marmalade.tts.data

import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.lang.UserLanguages
import java.lang.Character.UnicodeScript

/**
 * The sentence a voice preview speaks (#182), in the language the engine
 * speaks with that voice: [VoiceMeta.languageCode], which is the engine's
 * language for a shared voice on a Pocket language (a French voice on
 * Pocket Spanish previews in Spanish, as it will speak) and the voice's own
 * for VITS and cloud voices. Keyed by speech language, never by the app's UI
 * locale: these are spoken samples, so they don't live in the string
 * resources.
 *
 * Each line is how a native speaker would say "Hello, I'm <name>." The name
 * goes in only when it is written in the line's script: a Hindi or
 * Japanese model spells a Latin "Rasa" out letter by letter, so those
 * voices get the [PreviewLine.plain] line instead. Both lines suit a male
 * or a female voice (no "encantada" / "ravi").
 */
object PreviewLines {

    /**
     * One language's lines. [named] holds `%s` for the voice's name; [plain]
     * has no name; [scripts] are the scripts a name may use to go in [named].
     */
    data class PreviewLine(
        val named: String,
        val plain: String,
        val scripts: Set<UnicodeScript>,
    )

    private val LATIN = setOf(UnicodeScript.LATIN)
    private val CYRILLIC = setOf(UnicodeScript.CYRILLIC)

    /** By [UserLanguages.code]: every language an engine or voice pack speaks. */
    val lines: Map<String, PreviewLine> = mapOf(
        "en" to PreviewLine("Hello, I'm %s.", "Hello, nice to meet you.", LATIN),
        "es" to PreviewLine("Hola, soy %s.", "Hola, mucho gusto.", LATIN),
        "fr" to PreviewLine("Bonjour, je m'appelle %s.", "Bonjour, voici ma voix.", LATIN),
        "de" to PreviewLine("Hallo, ich bin %s.", "Hallo, schön, dich kennenzulernen.", LATIN),
        "it" to PreviewLine("Ciao, sono %s.", "Ciao, piacere di conoscerti.", LATIN),
        "pt" to PreviewLine("Olá, eu sou %s.", "Olá, muito prazer.", LATIN),
        "nl" to PreviewLine("Hallo, ik ben %s.", "Hallo, leuk je te ontmoeten.", LATIN),
        "sv" to PreviewLine("Hej, jag heter %s.", "Hej, trevligt att träffas.", LATIN),
        "is" to PreviewLine("Halló, ég heiti %s.", "Halló, gaman að kynnast þér.", LATIN),
        "uk" to PreviewLine("Привіт, я %s.", "Привіт! Приємно познайомитися.", CYRILLIC),
        "kk" to PreviewLine("Сәлеметсіз бе, менің атым %s.", "Сәлеметсіз бе! Танысқаныма қуаныштымын.", CYRILLIC),
        "hi" to PreviewLine("नमस्ते, मैं %s हूँ।", "नमस्ते, आपसे मिलकर खुशी हुई।", setOf(UnicodeScript.DEVANAGARI)),
        "ja" to PreviewLine(
            "こんにちは、%sです。",
            "はじめまして。よろしくお願いします。",
            setOf(UnicodeScript.HAN, UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA),
        ),
        "zh" to PreviewLine("你好，我是%s。", "你好，很高兴认识你。", setOf(UnicodeScript.HAN)),
    )

    /** The preview sentence for [voice]; English for a language without a line. */
    fun lineFor(voice: VoiceMeta): String {
        val line = lines[UserLanguages.code(voice.languageCode)] ?: lines.getValue("en")
        val name = nameOf(voice)
        // A name with no letters ("2181") isn't one to introduce yourself by.
        val letters = name.filter { it.isLetter() }
        val fits = letters.isNotEmpty() && letters.all { UnicodeScript.of(it.code) in line.scripts }
        return if (fits) line.named.replace("%s", name) else line.plain
    }

    /**
     * [VoiceMeta.spokenName] without a trailing "(…)" note: a VITS row is
     * "Chaowen (Chinese)", and the note is not part of the name.
     */
    internal fun nameOf(voice: VoiceMeta): String = voice.spokenName.substringBefore(" (").trim()
}
