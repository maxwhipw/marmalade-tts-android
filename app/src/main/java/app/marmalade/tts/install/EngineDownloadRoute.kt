package app.marmalade.tts.install

import app.marmalade.tts.BuildConfig

/**
 * Where an engine bundle or voice pack download is actually fetched from.
 *
 * Every build but one fetches the catalog URL as written: an asset on the
 * engines repo's GitHub releases. A release-candidate build
 * (`-PsmokeRelease`, app id `app.marmalade.tts.rc`, never distributed) built
 * with `-PrcDownloadBase=<url>` fetches the same files from
 * `<base>/<tag>/<file>` instead: a private mirror, for testing bundles that
 * aren't uploaded to GitHub yet (#263).
 *
 * Only the fetch moves. The catalogs, `.install_meta.json` and the
 * `EngineBundle` log lines keep the GitHub URL, so the release scripts that
 * parse them (scripts/voice-library/pre_upload_check.py,
 * scripts/release-smoke/bundles.py) see the same thing in every build. The
 * sha256 check after download is unchanged, so a mirror can't serve
 * different files.
 */
object EngineDownloadRoute {

    /** The engines repo's release-asset prefix; `<tag>/<file>` follows it. */
    const val ENGINES_RELEASES: String =
        "https://github.com/maxwhipw/marmalade-tts-android-engines/releases/download/"

    /**
     * The URL to fetch for catalog [url]: [url] itself, unless [base] is set
     * and [url] is an engines-repo release asset. [base] is empty in every
     * build but an RC given `-PrcDownloadBase`.
     */
    fun resolve(url: String, base: String = BuildConfig.RC_DOWNLOAD_BASE): String =
        if (base.isEmpty() || !url.startsWith(ENGINES_RELEASES)) {
            url
        } else {
            base.trimEnd('/') + "/" + url.removePrefix(ENGINES_RELEASES)
        }
}
