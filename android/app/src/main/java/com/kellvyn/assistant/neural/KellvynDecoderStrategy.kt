package com.kellvyn.assistant.neural

/** Decoder selected only from held-out VALIDATION, then verified once on held-out TEST. */
internal enum class KellvynDecoderStrategy {
    GREEDY,
    BEAM_SEARCH
}
