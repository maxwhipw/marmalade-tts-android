package app.marmalade.tts.engine

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * One of the pieces an engine cuts a request's text into: its [index], and a
 * hash of the text of every piece [before] it.
 */
data class TextPiece(val index: Int, val before: Int) {
    companion object {
        fun of(pieces: List<String>, index: Int) = TextPiece(index, pieces.subList(0, index).hashCode())
    }
}

/**
 * Leave out what comes before the piece [to]: the in-app reader's way back
 * into a paragraph whose unfinished render was cancelled (#420). An engine
 * without support ignores it and renders the whole text.
 */
class SkipPieces(val to: TextPiece) : AbstractCoroutineContextElement(SkipPieces) {
    companion object Key : CoroutineContext.Key<SkipPieces> {
        /**
         * How many of [pieces] to leave out. None when they don't begin with
         * the same text as in the render the place comes from (a rule or the
         * model changed in between): the index would point at other words, and
         * hearing a sentence twice beats missing one.
         */
        fun count(context: CoroutineContext, pieces: List<String>): Int {
            val to = context[SkipPieces]?.to ?: return 0
            return if (to.index < pieces.size && TextPiece.of(pieces, to.index) == to) to.index else 0
        }
    }
}
