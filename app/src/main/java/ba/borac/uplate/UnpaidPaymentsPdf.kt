package ba.borac.uplate

import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import java.io.ByteArrayOutputStream
import java.util.Locale

internal fun createUnpaidPaymentsPdf(
    groupName: String,
    month: String,
    unpaidPeople: List<Person>
): ByteArray {
    val document = PdfDocument()
    val output = ByteArrayOutputStream()
    val pageWidth = 595
    val pageHeight = 842
    val left = 40f

    val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        textSize = 18f
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        textSize = 11f
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    }
    val boldPaint = Paint(bodyPaint).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.LTGRAY
        strokeWidth = 1f
    }

    var pageNumber = 1
    var page = document.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create())
    var canvas = page.canvas

    fun drawHeader() {
        canvas.drawText("Izvještaj mjesečnih uplata", left, 50f, titlePaint)
        canvas.drawText("Grupa: $groupName", left, 77f, bodyPaint)
        canvas.drawText("Mjesec: $month", left, 96f, bodyPaint)
        canvas.drawText("Bez evidentirane uplate: ${unpaidPeople.size}", left, 118f, boldPaint)
        canvas.drawText("Osoba", left, 157f, boldPaint)
        canvas.drawText("Mjesečni iznos", 420f, 157f, boldPaint)
        canvas.drawLine(left, 166f, pageWidth - left, 166f, linePaint)
    }

    fun drawFooter() {
        canvas.drawText("Strana $pageNumber", left, 816f, bodyPaint)
    }

    fun fit(text: String, maxWidth: Float): String {
        if (bodyPaint.measureText(text) <= maxWidth) return text
        var shortened = text
        while (shortened.isNotEmpty() && bodyPaint.measureText("$shortened...") > maxWidth) {
            shortened = shortened.dropLast(1)
        }
        return "$shortened..."
    }

    try {
        drawHeader()
        var y = 190f
        if (unpaidPeople.isEmpty()) {
            canvas.drawText("Nema osoba bez evidentirane uplate za ovaj mjesec.", left, y, bodyPaint)
        } else {
            unpaidPeople.forEach { person ->
                if (y > 780f) {
                    drawFooter()
                    document.finishPage(page)
                    pageNumber++
                    page = document.startPage(
                        PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create()
                    )
                    canvas = page.canvas
                    drawHeader()
                    y = 190f
                }
                canvas.drawText(fit(person.name, 350f), left, y, bodyPaint)
                val amount = String.format(Locale.getDefault(), "%.2f KM", person.monthlyAmount)
                canvas.drawText(amount, 420f, y, bodyPaint)
                canvas.drawLine(left, y + 7f, pageWidth - left, y + 7f, linePaint)
                y += 26f
            }
        }
        drawFooter()
        document.finishPage(page)
        document.writeTo(output)
        return output.toByteArray()
    } finally {
        document.close()
    }
}
