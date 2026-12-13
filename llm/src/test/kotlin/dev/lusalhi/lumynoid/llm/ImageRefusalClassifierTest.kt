package dev.lusalhi.lumynoid.llm

import dev.lusalhi.lumynoid.core.LlmError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** When an answer to a request with images is a refusal of the images, and which kind (AD-33). */
class ImageRefusalClassifierTest {
    private fun classify(status: Int?, body: String?) = ImageRefusalClassifier.classify(status, body)

    private fun body(message: String) = """{"error":{"message":${kotlinx.serialization.json.JsonPrimitive(message)}}}"""

    @Test
    fun wordsFromAKnownSourceSayTheModelTakesNoImages() {
        assertEquals(
            LlmError.ImagesUnsupported,
            classify(404, body("No endpoints found that support image input. To learn more about provider routing, visit: https://x")),
        )
        assertEquals(
            LlmError.ImagesUnsupported,
            classify(400, body("Invalid content type. image_url is only supported by certain models.")),
        )
        // Escapes and line breaks cannot split a phrase.
        assertEquals(LlmError.ImagesUnsupported, classify(404, "{\"error\":{\"message\":\"No endpoints found\\nthat support  image input\"}}"))
    }

    @Test
    fun aCountRefusalIsACountAndZeroMeansNoImagesForTheTask() {
        assertEquals(LlmError.ImagesRejected(countOrSize = true), classify(400, body("At most 1 image(s) may be provided in one request.")))
        assertEquals(LlmError.ImagesRejected(countOrSize = true), classify(400, body("at most 20 images may be provided in one request")))
        assertEquals(LlmError.ImagesRejected(countOrSize = false), classify(400, body("At most 0 image(s) may be provided in one request.")))
    }

    @Test
    fun a413ThatIsNotAnOverflowIsASizeRefusalWithOrWithoutItsBody() {
        assertEquals(LlmError.ImagesRejected(countOrSize = true), classify(413, body("Request Entity Too Large")))
        assertEquals(LlmError.ImagesRejected(countOrSize = true), classify(413, null))
    }

    @Test
    fun anyOtherRefusalIsUnknownAndDoesNotNeedItsBody() {
        for (status in listOf(400, 404, 415, 422)) {
            assertEquals(LlmError.ImagesRejected(countOrSize = false), classify(status, body("Invalid request")), "$status")
            // A body that was too large to read, or not read at all, still counts: the status alone is the word.
            assertEquals(LlmError.ImagesRejected(countOrSize = false), classify(status, null), "$status without a body")
        }
        assertEquals(LlmError.ImagesRejected(countOrSize = false), classify(400, "plain text, not json"))
    }

    @Test
    fun anOutageIsNotARefusalUnlessItsTextNamesImages() {
        for (status in listOf(500, 502, 503, 529)) {
            assertNull(classify(status, null), "$status")
            assertNull(classify(status, body("Service Unavailable")), "$status")
        }
        assertEquals(LlmError.ImagesRejected(countOrSize = false), classify(500, body("Failed to process image data")))
        assertEquals(LlmError.ImagesRejected(countOrSize = false), classify(200, body("this model cannot take image input")))
    }

    @Test
    fun signInQuotaAndRateLimitErrorsNeverBlameTheImages() {
        for (status in listOf(401, 402, 403, 429)) {
            assertNull(classify(status, body("Too many requests for image input")), "$status")
            assertNull(classify(status, null), "$status")
        }
    }

    @Test
    fun anErrorFrameWithNoStatusIsARefusalAndOneWithAServerStatusIsNot() {
        assertEquals(LlmError.ImagesRejected(countOrSize = false), classify(null, """{"message":"something went wrong"}"""))
        assertEquals(LlmError.ImagesRejected(countOrSize = false), classify(ImageRefusalClassifier.statusOfFrame(frame("""{"code":400,"message":"bad"}""")), "bad"))
        assertNull(classify(ImageRefusalClassifier.statusOfFrame(frame("""{"code":502,"message":"upstream"}""")), "upstream"))
        assertNull(classify(ImageRefusalClassifier.statusOfFrame(frame("""{"code":"429","message":"slow down"}""")), "slow down"))
    }

    @Test
    fun theStatusOfAFrameIsReadFromTheFieldsProvidersUse() {
        assertEquals(400, ImageRefusalClassifier.statusOfFrame(frame("""{"code":400}""")))
        assertEquals(502, ImageRefusalClassifier.statusOfFrame(frame("""{"status":"502"}""")))
        assertEquals(413, ImageRefusalClassifier.statusOfFrame(frame("""{"status_code":413}""")))
        assertEquals(400, ImageRefusalClassifier.statusOfFrame(frame("""{"code":"invalid_request_error"}""")))
        assertNull(ImageRefusalClassifier.statusOfFrame(frame("""{"code":"something_new","type":"also_new"}""")))
        assertNull(ImageRefusalClassifier.statusOfFrame(null))
        assertEquals(400, ImageRefusalClassifier.statusOfAnthropicType("invalid_request_error"))
        assertEquals(413, ImageRefusalClassifier.statusOfAnthropicType("request_too_large"))
        assertEquals(529, ImageRefusalClassifier.statusOfAnthropicType("overloaded_error"))
        assertNull(ImageRefusalClassifier.statusOfAnthropicType("something_new"))
    }

    @Test
    fun aCountOrSizeRefusalWhoseTextHoldsAnUnsupportedPhraseStillSavesNothingAboutTheModel() {
        assertEquals(
            LlmError.ImagesRejected(countOrSize = true),
            classify(400, body("At most 1 image(s) may be provided in one request. image_url is only supported by certain models.")),
        )
        assertEquals(
            LlmError.ImagesRejected(countOrSize = true),
            classify(413, body("Too large. No endpoints found that support image input")),
        )
        // Without a count or a 413 the phrase is still what it always was.
        assertEquals(LlmError.ImagesUnsupported, classify(400, body("No endpoints found that support image input")))
    }

    @Test
    fun symbolicNamesWithoutANumberStandForTheirStatusInBothFormatsSoOnlyUnknownOnesAreRefusals() {
        val names = mapOf(
            "server_error" to 500, "internal_error" to 500, "internal_server_error" to 500, "service_unavailable" to 503,
            "api_error" to 500, "overloaded_error" to 529, "timeout" to 504, "timeout_error" to 504,
            "rate_limit_exceeded" to 429, "rate_limit_error" to 429, "insufficient_quota" to 402, "billing_error" to 402,
            "authentication_error" to 401, "invalid_api_key" to 401, "permission_error" to 403,
        )
        for ((name, status) in names) {
            assertEquals(status, ImageRefusalClassifier.statusOfAnthropicType(name), name)
            for (key in listOf("code", "type")) {
                val read = ImageRefusalClassifier.statusOfFrame(frame("""{"$key":"$name","message":"m"}"""))
                assertEquals(status, read, "$key $name")
                // None of them is read as a refusal of images.
                assertNull(classify(read, "m"), "$key $name")
            }
        }
        assertNull(ImageRefusalClassifier.statusOfAnthropicType("a_new_error"))
        assertEquals(LlmError.ImagesRejected(false), classify(ImageRefusalClassifier.statusOfAnthropicType("a_new_error"), "m"))
    }

    private fun frame(json: String) = wireJson.parseToJsonElement(json)
}
