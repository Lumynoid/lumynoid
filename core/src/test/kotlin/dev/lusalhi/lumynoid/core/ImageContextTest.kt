package dev.lusalhi.lumynoid.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What a request carries of the pictures a user attached, and what it tells instead of the ones it leaves out (AD-33). */
class ImageContextTest {
    private var n = 0
    private val pictureBytes = HashMap<String, ByteArray>()

    private fun picture(name: String, width: Int = 56, height: Int = 28, bytes: Int = 100): Attachment {
        val id = "blob-${n++}"
        pictureBytes[id] = ByteArray(bytes) { (it + n).toByte() }
        return Attachment("attachments/$name", "image/jpeg", 9_999, AttachmentImage(id, "sha-$id", bytes.toLong(), width, height))
    }

    private fun user(task: String, text: String, vararg files: Attachment) =
        TaskEvent.UserMessage("e${n++}", task, n.toLong(), Origin.User, text, attachments = files.toList())

    private fun answer(task: String) = TaskEvent.AssistantMessage("e${n++}", task, n.toLong(), "ok")

    private fun request(history: List<TaskEvent>, taskId: String, loaded: Map<String, ByteArray> = pictureBytes) =
        ContextAssembler.capture(history, taskId, images = loaded)

    private fun LlmRequest.lastUser() = messages.last { it.role == Role.USER }

    @Test
    fun pictureCopiesTravelWithTheirPathTextInTheOrderTheyWereAttached() {
        val first = picture("a.jpg")
        val second = picture("b.jpg")
        val sent = assertNotNull(request(listOf(user("t1", "look", first, second)), "t1").fit())

        val message = sent.lastUser()
        assertEquals(listOf("sha-${first.image!!.blobId}", "sha-${second.image!!.blobId}"), message.images.map { it.sha256 })
        assertEquals(listOf(pictureBytes.getValue(first.image!!.blobId).toList(), pictureBytes.getValue(second.image!!.blobId).toList()), message.images.map { it.data.toList() })
        assertTrue("- attachments/a.jpg (image/jpeg, 9999 bytes)" in message.content)
        assertFalse("not shown" in message.content)
        assertFalse(sent.currentImagesLeftOut)
    }

    @Test
    fun aMessageWithoutCopiesHasExactlyTheTextItHadBefore() {
        val plain = Attachment("attachments/data.csv", "text/csv", 12)
        val withText = assertNotNull(request(listOf(user("t1", "look", plain)), "t1").fit()).lastUser()
        assertEquals("look" + AttachmentLine.of(user("t1", "look", plain)) + SentLine.of(user("t1", "look")), withText.content)
        assertTrue(withText.images.isEmpty())
    }

    @Test
    fun aCopyThatCouldNotBeReadIsToldByItsPathAndTheNoticeFlagIsSet() {
        val lost = picture("lost.jpg")
        val sent = assertNotNull(request(listOf(user("t1", "look", lost)), "t1", loaded = emptyMap()).fit())

        assertTrue(sent.lastUser().images.isEmpty())
        assertTrue(sent.lastUser().content.contains("[Images not shown to you: attachments/lost.jpg. The files are in the workspace.]"))
        assertTrue(sent.currentImagesLeftOut)
    }

    @Test
    fun theLeftOutLineSitsWithTheAttachmentLinesAndTheSentTimeLineStaysLast() {
        val lost = picture("lost.jpg")
        val message = TaskEvent.UserMessage("e1", "t1", 1_000L, Origin.User, "look", attachments = listOf(lost), zoneId = "UTC")
        val content = assertNotNull(ContextAssembler.capture(listOf(message), "t1", images = emptyMap()).fit()).lastUser().content

        val header = content.indexOf(AttachmentLine.HEADER)
        val footer = content.indexOf(AttachmentLine.FOOTER)
        val leftOut = content.indexOf("[Images not shown to you:")
        val sent = content.indexOf("[Sent ")
        assertTrue(header in 0 until footer && footer < leftOut && leftOut < sent, content)
        assertTrue(content.endsWith("UTC]"), content)
    }

    @Test
    fun theModesSendAllTheNewestOrNoneAndTellThePathsOfTheRest() {
        val files = arrayOf(picture("a.jpg"), picture("b.jpg"), picture("c.jpg"))
        val context = request(listOf(user("t1", "look", *files)), "t1")

        val all = assertNotNull(context.fit(images = ImageMode.ALL))
        assertEquals(3, all.lastUser().images.size)

        val newest = assertNotNull(context.fit(images = ImageMode.NEWEST))
        assertEquals(listOf("sha-${files[2].image!!.blobId}"), newest.lastUser().images.map { it.sha256 })
        assertTrue("[Images not shown to you: attachments/a.jpg, attachments/b.jpg." in newest.lastUser().content)
        assertTrue(newest.currentImagesLeftOut)

        val none = assertNotNull(context.fit(images = ImageMode.NONE))
        assertTrue(none.lastUser().images.isEmpty())
        assertTrue("attachments/a.jpg, attachments/b.jpg, attachments/c.jpg." in none.lastUser().content)
        assertTrue(none.currentImagesLeftOut)
    }

    @Test
    fun aRequestCarriesTheTwentyNewestPicturesAndTheOldestBecomesPathText() {
        val old = picture("old.jpg")
        val history = listOf(
            user("t1", "first", old), answer("t1"),
            user("t2", "second", *Array(10) { picture("m$it.jpg") }), answer("t2"),
            user("t3", "third", *Array(10) { picture("n$it.jpg") }),
        )
        val sent = assertNotNull(request(history, "t3").fit())

        assertEquals(20, sent.messages.sumOf { it.images.size })
        val oldMessage = sent.messages.first { it.role == Role.USER && "first" in it.content }
        assertTrue(oldMessage.images.isEmpty())
        assertTrue("[Images not shown to you: attachments/old.jpg." in oldMessage.content)
        // An older message losing its picture is no reason to tell the user: the message that is answered has all of its own.
        assertFalse(sent.currentImagesLeftOut)
    }

    @Test
    fun aRequestCarriesAtMostFifteenMebibytesOfPicturesNewestFirst() {
        val big = 4 * 1024 * 1024
        val oldest = picture("a.jpg", bytes = big)
        val files = arrayOf(oldest, picture("b.jpg", bytes = big), picture("c.jpg", bytes = big), picture("d.jpg", bytes = big))
        val sent = assertNotNull(request(listOf(user("t1", "look", *files)), "t1").fit())

        assertEquals(3, sent.lastUser().images.size)
        assertFalse(sent.lastUser().images.any { it.sha256 == oldest.image!!.sha256 })
        assertTrue("[Images not shown to you: attachments/a.jpg." in sent.lastUser().content)
        assertTrue(sent.currentImagesLeftOut)
    }

    @Test
    fun theReadingIsChosenFromStoredSizesWithinTheSameLimits() {
        val big = 4 * 1024 * 1024
        val history = listOf(
            user("t1", "old", picture("a.jpg", bytes = 10)), answer("t1"),
            user("t2", "now", picture("b.jpg", bytes = big), picture("c.jpg", bytes = big), picture("d.jpg", bytes = big), picture("e.jpg", bytes = big)),
            user("queued", "behind", picture("never.jpg")),
        )
        val chosen = ContextAssembler.picturesFor(history, "t2")

        // Newest first; the fourth does not fit and nothing older is taken after it; a message queued behind is not looked at.
        assertEquals(3, chosen.size)
        assertEquals(listOf(big.toLong()), chosen.map { it.size }.distinct())
        assertFalse(chosen.any { it.size == 10L })
    }

    @Test
    fun theReadingIgnoresPicturesOfTurnsARequestDoesNotKeep() {
        val kept = picture("kept.jpg", bytes = 10)
        val waiting = (0 until 25).map { picture("w$it.jpg", bytes = 10) }
        val history = listOf(
            user("t1", "old", kept), answer("t1"),
            // A task that still waits (no answer, no end) is left out of every later request.
            user("waiting", "pending", *waiting.toTypedArray()),
            user("now", "current"),
        )

        assertEquals(listOf(kept.image), ContextAssembler.picturesFor(history, "now"))
        // And the request built from it carries the kept picture.
        val sent = assertNotNull(ContextAssembler.capture(history, "now", images = pictureBytes).fit())
        assertEquals(1, sent.messages.sumOf { it.images.size })
    }

    @Test
    fun pictureCostsCountInTheEstimateAtTheirSizeInTokens() {
        val plainRequest = request(listOf(user("t1", "look")), "t1").fit()
        val withPicture = request(listOf(user("t1", "look", picture("a.jpg", width = 1_176, height = 1_568))), "t1").fit()
        val plain = assertNotNull(plainRequest).estimatedTokens
        val tokens = ImageLimits.tokens(1_176, 1_568)

        assertEquals(42 * 56, tokens)
        // The path text of the attachment adds a little; the picture adds its tokens.
        assertTrue(assertNotNull(withPicture).estimatedTokens - plain in tokens..(tokens + 200), "${withPicture!!.estimatedTokens - plain}")
    }

    @Test
    fun aPictureNeverMakesARequestFailItIsLeftOutWhenTheLimitHasNoRoomForIt() {
        val file = picture("huge.jpg", width = 1_568, height = 1_568)
        val context = request(listOf(user("t1", "look", file)), "t1")
        val tokens = ImageLimits.tokens(1_568, 1_568)

        // A limit that holds the text and not the picture still gives a request.
        val tight = assertNotNull(context.fit(contextLimit = tokens / 2))
        assertTrue(tight.lastUser().images.isEmpty())
        assertTrue(tight.currentImagesLeftOut)
        // One with room for both sends it.
        val roomy = assertNotNull(context.fit(contextLimit = tokens * 3))
        assertEquals(1, roomy.lastUser().images.size)
    }

    @Test
    fun theTextOfAnEarlierTurnIsKeptBeforeItsPictureAndTheNewMessageIsNeverTrimmed() {
        val old = picture("old.jpg", width = 1_568, height = 1_568)
        val history = listOf(user("t1", "earlier question", old), answer("t1"), user("t2", "now"))
        val tokens = ImageLimits.tokens(1_568, 1_568)

        val sent = assertNotNull(request(history, "t2").fit(contextLimit = tokens / 2))

        val earlier = sent.messages.first { it.role == Role.USER && "earlier question" in it.content }
        assertTrue(earlier.images.isEmpty())
        assertTrue("[Images not shown to you: attachments/old.jpg" in earlier.content)
        assertEquals("now", sent.lastUser().content)
        // The message that is answered has no picture, so there is nothing to tell the user about it.
        assertFalse(sent.currentImagesLeftOut)
    }

    @Test
    fun theSwitchOfMessagesAfterATranscriptKeepsThePictures() {
        val file = picture("a.jpg")
        val context = request(listOf(user("t1", "look", file)), "t1")
        val sent = assertNotNull(context.fit(transcript = LlmMessage::copy))
        assertEquals(1, sent.lastUser().images.size)
    }

    @Test
    fun aPictureCopyNeverShowsItsBytesInATextOrTheLog() {
        val part = ImagePart("image/jpeg", 10, 20, "abc", byteArrayOf(1, 2, 3))
        val message = LlmMessage(Role.USER, "x", images = listOf(part))
        assertFalse(message.toString().contains("[1, 2, 3]"))
        assertEquals(part, ImagePart("image/jpeg", 10, 20, "abc", byteArrayOf(9)))
    }

    @Test
    fun theStoredCopyOfAnAttachmentReadsBackAndAnOldMessageHasNone() {
        val message = user("t1", "look", picture("a.jpg", width = 3, height = 4))
        val decoded = TaskEventJson.decode(TaskEventJson.encode(message)) as TaskEvent.UserMessage
        assertEquals(message, decoded)
        val old = TaskEventJson.decode(
            """{"type":"user_message","id":"1","taskId":"t","at":1,"origin":{"type":"user"},"text":"x","attachments":[{"path":"attachments/a.csv","mediaType":"text/csv","size":3}]}""",
        ) as TaskEvent.UserMessage
        assertEquals(null, old.attachments.single().image)
        // A message without a picture stores no image field and no flag, so its stored form does not change.
        assertFalse("image" in TaskEventJson.encode(user("t1", "x", Attachment("attachments/a.csv", "text/csv", 3))))
        assertFalse("imagesLeftOut" in TaskEventJson.encode(TaskEvent.AssistantMessage("a", "t", 1, "hi")))
        assertTrue(TaskEventJson.decode(TaskEventJson.encode(TaskEvent.AssistantMessage("a", "t", 1, "hi", imagesLeftOut = true))).let { (it as TaskEvent.AssistantMessage).imagesLeftOut })
    }
}
