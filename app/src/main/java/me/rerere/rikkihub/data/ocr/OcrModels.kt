package me.rerere.rikkihub.data.ocr

data class OcrPoint(
    val x: Float,
    val y: Float,
)

data class OcrTextBlock(
    val text: String,
    val confidence: Float,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val quad: List<OcrPoint>,
)

data class OcrRecognitionResult(
    val blocks: List<OcrTextBlock>,
    val joinedText: String,
)

class OfflineOcrNotInstalledException : IllegalStateException("Offline OCR model is not installed")

enum class OfflineOcrErrorReason {
    NETWORK,
    CHECKSUM_MISMATCH,
    STORAGE,
    CANCELLED,
}

sealed interface OfflineOcrModelState {
    data object NotInstalled : OfflineOcrModelState

    /**
     * [currentFileIndex] is 1-based (`1..totalFiles`) for direct display in progress strings.
     */
    data class Downloading(
        val progress: Float,
        val currentFileIndex: Int,
        val totalFiles: Int,
        val downloadedBytes: Long,
        val totalBytes: Long,
    ) : OfflineOcrModelState

    data object Verifying : OfflineOcrModelState

    data class Ready(
        val sizeBytes: Long,
    ) : OfflineOcrModelState

    data class Error(
        val reason: OfflineOcrErrorReason,
        val detail: String? = null,
    ) : OfflineOcrModelState
}

data class OfflineOcrModelFileSpec(
    val localName: String,
    val expectedBytes: Long,
    val sha256: String,
    val urls: List<String>,
)

object OfflineOcrModelSpec {
    const val PACK_VERSION = "ppocrv6_hybrid_v1"
    const val DET_MODEL_FILE = "det.onnx"
    const val REC_MODEL_FILE = "rec.onnx"
    const val REC_DICT_FILE = "rec.yml"

    val FILES: List<OfflineOcrModelFileSpec> = listOf(
        OfflineOcrModelFileSpec(
            localName = DET_MODEL_FILE,
            expectedBytes = 1_780_590L,
            sha256 = "193bab7a04fca699a6c82e6abb5b81bdb28177f0abd4062552b04908dafb19f8",
            urls = listOf(
                "https://modelscope.cn/models/PaddlePaddle/PP-OCRv6_tiny_det_onnx/resolve/master/inference.onnx",
                "https://huggingface.co/PaddlePaddle/PP-OCRv6_tiny_det_onnx/resolve/main/inference.onnx",
            ),
        ),
        OfflineOcrModelFileSpec(
            localName = REC_MODEL_FILE,
            expectedBytes = 21_159_378L,
            sha256 = "5435fd747c9e0efe15a96d0b378d5bd157e9492ed8fd80edf08f30d02fa24634",
            urls = listOf(
                "https://modelscope.cn/models/PaddlePaddle/PP-OCRv6_small_rec_onnx/resolve/master/inference.onnx",
                "https://huggingface.co/PaddlePaddle/PP-OCRv6_small_rec_onnx/resolve/main/inference.onnx",
            ),
        ),
        OfflineOcrModelFileSpec(
            localName = REC_DICT_FILE,
            expectedBytes = 150_579L,
            sha256 = "ab078671bb49f06228eadccd34f1bb501e157f7a047095ffb943ba81512c77d1",
            urls = listOf(
                "https://modelscope.cn/models/PaddlePaddle/PP-OCRv6_small_rec_onnx/resolve/master/inference.yml",
                "https://huggingface.co/PaddlePaddle/PP-OCRv6_small_rec_onnx/resolve/main/inference.yml",
            ),
        ),
    )

    val totalExpectedBytes: Long = FILES.sumOf { it.expectedBytes }
}
