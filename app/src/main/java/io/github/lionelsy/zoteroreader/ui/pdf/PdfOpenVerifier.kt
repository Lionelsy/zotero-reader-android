package io.github.lionelsy.zoteroreader.ui.pdf
import io.github.lionelsy.zoteroreader.domain.AppStrings
import java.io.File

/** Verifies a resolved PDF really opens before any read / continue-reading side effect. */
internal interface PdfOpenVerifier {
    suspend fun verify(file: File): Result<Unit>
}
/** Production probe: real PdfPageRenderer.open, then close the probe renderer at once. */
internal class AndroidPdfOpenVerifier(private val strings: AppStrings) : PdfOpenVerifier {
    override suspend fun verify(file: File): Result<Unit> =
        PdfPageRenderer.open(file, strings).map { renderer -> renderer.close() }
}
