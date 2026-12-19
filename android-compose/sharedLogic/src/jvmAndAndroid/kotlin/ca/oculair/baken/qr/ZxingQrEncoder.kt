package ca.oculair.baken.qr

import ca.oculair.baken.data.pairing.QrEncoder
import ca.oculair.baken.data.pairing.QrModules

/** [QrEncoder] for Android and desktop, over the zxing-backed [QrCode]. */
object ZxingQrEncoder : QrEncoder {
    override fun encode(content: String): QrModules {
        val matrix = QrCode.encode(content)
        return QrModules(matrix.size) { row, col -> matrix[row, col] }
    }
}
