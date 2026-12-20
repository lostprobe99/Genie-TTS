package com.genie.tts.speech.g2p

/**
 * 把一句 mixed 音素拼成 text_bert。
 * 中文段向 [chineseFeatures] 要韵律；英文段保持零。长度必须等于音素数乘 [BertAlign.DIM]。
 */
internal object MixedBert {
    fun assemble(
        spoken: SpokenText,
        ready: Boolean,
        chineseFeatures: (PhoneResult) -> FloatArray?,
    ): FloatArray {
        val length = spoken.ids.size
        val values = FloatArray(length * BertAlign.DIM)
        if (!ready) return values
        var offset = 0
        for (segment in spoken.segments) {
            when (segment) {
                is SpeechSegment.Chinese -> {
                    val count = segment.result.ids.size
                    val features = chineseFeatures(segment.result)
                    if (features != null && features.size == count * BertAlign.DIM) {
                        features.copyInto(values, offset * BertAlign.DIM)
                    }
                    offset += count
                }
                is SpeechSegment.English -> offset += segment.count
            }
        }
        return values
    }

    fun phoneCount(spoken: SpokenText): Int {
        var total = 0
        for (segment in spoken.segments) {
            total += when (segment) {
                is SpeechSegment.Chinese -> segment.result.ids.size
                is SpeechSegment.English -> segment.count
            }
        }
        return total
    }
}
