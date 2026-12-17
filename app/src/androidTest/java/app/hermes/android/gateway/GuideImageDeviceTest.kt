package app.hermes.android.gateway

import android.graphics.Bitmap
import android.graphics.Color
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64

class GuideImageDeviceTest {
    private fun make(width: Int, height: Int, format: Bitmap.CompressFormat): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(Color.BLUE)
            val output = ByteArrayOutputStream()
            assertTrue(bitmap.compress(format, 90, output))
            output.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun acceptsOnlyAnIntactJpegCropWithinBothLimits() {
        val side = PhoneProtocol.GUIDE_IMAGE_SIDE
        val jpeg = make(side, 40, Bitmap.CompressFormat.JPEG)
        val image = checkNotNull(GuideImage.read(jpeg))
        val url = image.content("颜色").getJSONObject(1).getJSONObject("image_url").getString("url")
        assertArrayEquals(jpeg, Base64.getDecoder().decode(url.removePrefix("data:image/jpeg;base64,")))
        assertNull(GuideImage.read(jpeg.copyOf(jpeg.size - 8)))
        assertNull(GuideImage.read(make(30, 30, Bitmap.CompressFormat.PNG)))
        assertNull(GuideImage.read(make(side + 1, 40, Bitmap.CompressFormat.JPEG)))
        assertNull(GuideImage.read(make(40, side + 1, Bitmap.CompressFormat.JPEG)))
    }
}
