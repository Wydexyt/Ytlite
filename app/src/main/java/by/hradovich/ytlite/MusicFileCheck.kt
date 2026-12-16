package by.hradovich.ytlite

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DummyTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.mp4.Mp4Extractor
import java.io.File
import java.io.IOException

/** Проверяем приватный файл теми же экстракторами, что и при локальном воспроизведении. */
@UnstableApi
internal object MusicFileCheck {
    fun check(file: File) {
        file.inputStream().use { stream ->
            val total = file.length()
            fun input(at: Long): DefaultExtractorInput {
                if (at !in 0 until total) throw IOException("Bad audio position")
                stream.channel.position(at)
                return DefaultExtractorInput(DataReader { buffer, offset, length ->
                    stream.read(buffer, offset, length)
                }, at, total)
            }
            val candidates = listOf<() -> Extractor>({ FragmentedMp4Extractor() }, { Mp4Extractor() }, { MatroskaExtractor() })
            for (create in candidates) {
                val parser = create()
                try {
                    var src = input(0)
                    if (!parser.sniff(src)) continue
                    src.resetPeekPosition()
                    var audio = false
                    var video = false
                    val discard = DummyTrackOutput()
                    val sample = object : TrackOutput by discard {
                        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int,
                                                    cryptoData: TrackOutput.CryptoData?) {
                            if (size > 0) audio = true
                        }
                    }
                    parser.init(object : ExtractorOutput {
                        override fun track(id: Int, type: Int): TrackOutput {
                            if (type == C.TRACK_TYPE_VIDEO) video = true
                            return if (type == C.TRACK_TYPE_AUDIO) sample else discard
                        }
                        override fun endTracks() = Unit
                        override fun seekMap(seekMap: SeekMap) = Unit
                    })
                    val seek = PositionHolder()
                    var attempts = 0
                    while (!audio && !video && attempts++ < 4096) {
                        when (parser.read(src, seek)) {
                            Extractor.RESULT_END_OF_INPUT -> break
                            Extractor.RESULT_SEEK -> src = input(seek.position)
                        }
                    }
                    if (audio && !video) return
                    break
                } finally {
                    parser.release()
                }
            }
        }
        throw IOException("No playable audio sample")
    }
}
