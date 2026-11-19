package app.marmalade.tts.preprocessing

import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.VitsVoiceCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #143: the `code` rule silently skips fenced blocks whole and inline spans
 * that look like a shell command, a path or a URL; plain words in backticks
 * stay for `markdown`. What's left reads as clean prose. On by default in
 * every profile, and language-neutral ([EngineProfiles.STRUCTURAL]).
 */
class CodeRuleTest {

    private val preprocessor = Preprocessor(rulesByName = PreprocessingRules.ALL.associateBy { it.name })

    private fun code(text: String) = preprocessor.apply(text, setOf("code"))
    /** The rule alone, without the pipeline's whitespace collapse. */
    private fun rule(text: String) = PreprocessingRules.ALL.first { it.name == "code" }.transform(text)
    /** The full pipeline: VITS Marmalade's default, every rule (Kitten's until #235). */
    private fun full(text: String) = preprocessor.apply(text, EngineProfiles.defaultsFor(VitsVoiceCatalog.ENGINE))

    // ── fenced blocks ───────────────────────────────────────────────

    @Test
    fun `a backtick fence with an info string goes whole`() {
        val text = "Run this:\n```bash\nsudo apt update\nsudo apt install foo\n```\nThen restart."
        assertEquals("Run this.\nThen restart.", code(text))
    }

    @Test
    fun `a fence with no info string goes whole`() {
        assertEquals("Before.\nAfter.", code("Before.\n```\nx = 1\ny = 2\n```\nAfter."))
    }

    @Test
    fun `a tilde fence with a language goes whole`() {
        assertEquals("Before.\nAfter.", code("Before.\n~~~python\nprint('hi')\n~~~\nAfter."))
    }

    @Test
    fun `bare tilde lines are scene breaks, not fences`() {
        // A pair of them used to swallow the scene between (review of #143).
        val story = "Chapter one began.\n~~~\nThe middle scene.\n~~~\nThe final scene."
        assertEquals(story, code(story))
        val tease = "The end.\n~~~\nShe smiled. \"Senpai~~~ wait for me!\"\nThe final scene."
        assertEquals(tease, code(tease))
        // Unclosed, even with a language: a tilde line is never worth the risk.
        assertEquals("A.\n~~~Interlude\nB.", code("A.\n~~~Interlude\nB."))
    }

    @Test
    fun `a longer fence closes only on a run at least as long`() {
        assertEquals("A.\nB.", code("A.\n````md\n```\ninner\n```\n````\nB."))
    }

    @Test
    fun `an indented fence in a list goes whole`() {
        assertEquals("1. Install.\n2. Run it.", code("1. Install:\n   ```sh\n   pnpm install\n   ```\n2. Run it."))
    }

    @Test
    fun `several blocks each go, the prose between them stays`() {
        val text = "First:\n```\na\n```\nSecond, the config:\n~~~toml\nb = 1\n~~~\nDone."
        assertEquals("First.\nSecond, the config.\nDone.", code(text))
    }

    @Test
    fun `blank lines around a block keep the paragraphs`() {
        assertEquals("Intro.\n\nOutro.", code("Intro.\n\n```\nls\n```\n\nOutro."))
    }

    @Test
    fun `an unclosed backtick fence runs to the end of the text`() {
        assertEquals("Run this.", code("Run this:\n```bash\nrm -rf build\nmake all"))
    }

    @Test
    fun `a bare unclosed fence goes alone, the text after it stays`() {
        // A stray closer (the text arrived split) or prose about fences.
        assertEquals("Then restart the service.", code("```\nThen restart the service."))
        assertEquals("Markdown fences use\nThat is all I know.", code("Markdown fences use ```\nThat is all I know."))
    }

    @Test
    fun `Windows line endings work too`() {
        assertEquals("Run this.\nThen restart.", code("Run this:\r\n```bash\r\nls -la\r\n```\r\nThen restart."))
    }

    @Test
    fun `a fence opened after text on its line goes`() {
        assertEquals("Run.\nDone.", code("Run: ```bash\nsudo reboot\n```\nDone."))
    }

    @Test
    fun `a closer glued to the last code line still closes`() {
        assertEquals("Try this.\nThen stop.", code("Try this.\n```\necho hi```\nThen stop."))
    }

    @Test
    fun `a fence on one line is an inline span`() {
        assertEquals("Type then enter.", code("Type ```ls -la``` then enter."))
        assertEquals("Call ```foo()``` here.", code("Call ```foo()``` here."))
    }

    // ── inline spans that go ────────────────────────────────────────

    @Test
    fun `inline shell commands go`() {
        for (cmd in listOf("sudo apt update", "git status", "pnpm install", "docker compose up", "adb devices", "cd app")) {
            assertEquals(cmd, "Now run it.", code("Now run `$cmd` it."))
        }
    }

    @Test
    fun `inline flags, pipes, operators and variables go`() {
        for (c in listOf("foo --verbose", "make -j", "cat a | wc", "a && b", "a || b", "echo hi > out", "$(date)", "\$HOME", "\${PATH}", "$ whoami")) {
            assertEquals(c, "Use it.", code("Use `$c` it."))
        }
    }

    @Test
    fun `inline paths go`() {
        for (path in listOf("/etc/hosts", "~/.bashrc", "./gradlew", "../lib", "C:\\Users\\me", "src/main.kt", "app/build.gradle.kts")) {
            assertEquals(path, "Open it now.", code("Open `$path` it now."))
        }
    }

    @Test
    fun `inline URLs go`() {
        for (url in listOf("https://example.com/a?b=1", "http://localhost:8080", "www.example.com", "ftp://host/file")) {
            assertEquals(url, "See it for more.", code("See `$url` it for more."))
        }
    }

    @Test
    fun `a double-backtick span goes too`() {
        assertEquals("Run it now.", code("Run ``git log --oneline`` it now."))
    }

    // ── inline spans that stay ──────────────────────────────────────

    @Test
    fun `plain words, identifiers and bare filenames stay`() {
        for (word in listOf("config", "true", "foo()", "config.json", "git", "and/or", "x")) {
            val text = "Set `$word` here."
            assertEquals(word, text, code(text))
        }
    }

    @Test
    fun `English words that are also commands need a path or filename`() {
        for (text in listOf("Select `find all references` from the menu.", "Then `make all` the changes.", "Use `head first` order.")) {
            assertEquals(text, text, code(text))
        }
        assertEquals("Then.", code("Then `cat notes.txt`."))
        assertEquals("Then.", code("Then `make -C build`."))
    }

    @Test
    fun `old-style quotes in backticks stay`() {
        val text = "`go away!' he cried, `or I shall make you.' And > went."
        assertEquals(text, code(text))
        // Paired single quotes are a command's argument.
        assertEquals("Run it.", code("Run `grep 'foo bar' notes` it."))
    }

    @Test
    fun `markdown then unwraps what stayed`() {
        assertEquals("Set config to true.", preprocessor.apply("Set `config` to `true`.", setOf("code", "markdown")))
        assertEquals("Edit config dot J S O N.", preprocessor.apply("Edit `config.json`.", setOf("code", "markdown", "filename")))
    }

    // ── clean text ──────────────────────────────────────────────────

    @Test
    fun `no space is left before punctuation`() {
        assertEquals("Then run.", code("Then run `npm test`."))
        assertEquals("Run, then wait.", code("Run `git pull`, then wait."))
        assertEquals("Done (see).", code("Done (see `/var/log/syslog`)."))
    }

    @Test
    fun `no doubled spaces`() {
        assertEquals("Run it now.", code("Run  `ls -la`  it now."))
    }

    @Test
    fun `a colon that introduced only code ends the sentence`() {
        assertEquals("Run this.", code("Run this: `sudo apt update`."))
        assertEquals("Run this.", code("Run this: `sudo apt update`"))
        assertEquals("Run this, then reboot.", code("Run this, then reboot: `sudo reboot`."))
        // A colon before more prose stays.
        assertEquals("Note: run it now.", code("Note: run `ls -la` it now."))
    }

    @Test
    fun `a sentence that was only code goes, punctuation and all`() {
        assertEquals("Update first. Then reboot.", code("Update first. `sudo apt update`. Then reboot."))
        assertEquals("Then reboot.", code("`sudo apt update`. Then reboot."))
        assertEquals("Ready?", code("Ready? `git push`!"))
    }

    @Test
    fun `a list of commands goes, its lead-in ends the sentence`() {
        val text = "Steps:\n- `git pull`\n- `pnpm install`\n- `pnpm test`\nThat's all."
        assertEquals("Steps.\nThat's all.", code(text))
    }

    @Test
    fun `brackets and quotes that held only code go, nested too`() {
        assertEquals("Run the build.", code("Run the build (`./gradlew assemble`)."))
        assertEquals("Type and press enter.", code("Type \"`ls -la`\" and press enter."))
        assertEquals("Run it now.", code("Run it (\"`make -j`\") now."))
    }

    @Test
    fun `a series of commands is one gap`() {
        assertEquals("Run.", code("Run `npm install`, `npm test`, and `npm run build`."))
        assertEquals("Is it?", code("Is it `git pull` or `git fetch`?"))
        assertEquals("Use to sync.", code("Use `git pull` and `git push` to sync."))
    }

    @Test
    fun `a list item that opened with code keeps its text`() {
        assertEquals("Flags:\n- prints more\n- says less", code("Flags:\n- `--verbose`: prints more\n- `-q` - says less"))
    }

    // Long inputs stay fast (review of #143: quadratic scans, deep recursion).

    @Test(timeout = 5_000)
    fun `long runs of spaces stay fast`() {
        val spaces = " ".repeat(20_000)
        assertEquals("Run it.", code("Run$spaces`ls -la`$spaces it."))
        assertEquals("Run this: now.", code("Run this: `ls -la`$spaces now."))
        assertEquals("now.", code("`ls -la`$spaces now."))
        assertEquals("Run, and wait.", code("Run `ls -la`,$spaces`git pull`$spaces, and wait."))
    }

    @Test(timeout = 5_000)
    fun `many fences stay fast`() {
        val fences = "Prose.\n```\nls\n```\n".repeat(3_000)
        assertEquals("Prose.\n".repeat(3_000).trimEnd(), code(fences))
        val tildes = "~~~\nprose line\n".repeat(4_000)
        assertEquals(tildes.trimEnd(), code(tildes))
    }

    @Test(timeout = 5_000)
    fun `long lists and runs of commands stay fast`() {
        val list = "Steps:\n" + "- `git pull`\n".repeat(1_000) + "Done."
        assertEquals("Steps.\nDone.", code(list))
        assertEquals("Run.", code("Run " + "`ls -la` ".repeat(5_000) + "."))
    }

    @Test(timeout = 5_000)
    fun `openers with no closing line stay fast`() {
        // #147 (found by the CLI): each searched the rest of the text for a closer.
        assertTrue('`' !in rule("x ```bash\n".repeat(20_000)))
        val tildes = "~~~py\n".repeat(20_000)
        assertEquals(tildes, rule(tildes))
    }

    // ── punctuation and untouched text (#147, found by the CLI) ─────

    @Test
    fun `an image link's bang isn't the code's punctuation`() {
        assertEquals("Run ![shot](a.png) now.", code("Run `ls -la` ![shot](a.png) now."))
        assertEquals("Done. ![a](b) ok.", code("Done. `ls -la` ![a](b) ok."))
        assertEquals("über ![img](a.png)", code("über ```sh\nls\n``` ![img](a.png)"))
        // Punctuation before a space, the end, more punctuation or a closing bracket still goes.
        assertEquals("Run this.", code("Run this, `ls -la`."))
        assertEquals("Done. Next", code("Done. `ls -la`. Next"))
        assertEquals("(Run it.)", code("(Run it, `ls -la`.)"))
    }

    @Test
    fun `text with no code comes back untouched`() {
        val prose = "Chapter one.\r\n\r\nShe said: \"go away!\" Then\rshe left (quietly), and that was that."
        assertEquals(prose, rule(prose))
        assertEquals("~~~\nscene\r~~~", rule("~~~\nscene\r~~~"))
    }

    @Test
    fun `code alone leaves nothing`() {
        assertEquals("", code("`sudo apt update`"))
        assertEquals("", code("```\nls\n```"))
        assertEquals("Run this.", full("Run this:\n```\nls\n```"))
    }

    @Test
    fun `the full pipeline reads no code`() {
        val text = "Install it:\n```bash\nsudo apt install foo -y\n```\nThen run `foo --help` or open `~/foo/config.toml`."
        assertEquals("Install it.\nThen run or open.", full(text))
    }

    // ── on by default, every language ───────────────────────────────

    @Test
    fun `code is on in every default profile`() {
        for ((engine, profile) in EngineProfiles.DEFAULT_PROFILES) {
            assertTrue("$engine has code", "code" in profile)
        }
        assertTrue("code" in EngineProfiles.STRUCTURAL)
        assertEquals("code", PreprocessingRules.ALL.first().name)
    }

    @Test
    fun `non-English utterances skip code too`() {
        val text = "Lancez ceci :\n```\nsudo apt update\n```\nPuis redémarrez avec `sudo reboot`."
        // A VITS voice in another language narrows to the structural rules
        // (French on Kitten did too, until #235); Pocket French has only those.
        for ((engine, voice) in listOf(
            VitsVoiceCatalog.ENGINE to VitsVoiceCatalog.DEFAULT_VOICE_ID,
            VitsVoiceCatalog.ENGINE to VitsVoiceCatalog.voiceId("uk-ukrainian_tts-medium#0"),
            PocketLanguages.FRENCH.engine to PocketLanguages.FRENCH.defaultVoiceId,
        )) {
            val rules = EngineProfiles.forUtterance(engine, voice, EngineProfiles.defaultsFor(engine), null)
            val out = preprocessor.apply(text, rules)
            assertEquals("$engine/$voice: $out", "Lancez ceci.\nPuis redémarrez avec.", out)
        }
    }

    // ── off = as before ─────────────────────────────────────────────

    @Test
    fun `with the rule off, markdown unwraps code as before`() {
        val text = "Run `sudo apt update` now.\n```\nls\n```"
        assertEquals("Run sudo apt update now.\nls", preprocessor.apply(text, setOf("markdown")))
    }
}
