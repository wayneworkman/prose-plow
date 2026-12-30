package us.theworkmans.proseplow.settings

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import us.theworkmans.proseplow.AppSession
import us.theworkmans.proseplow.SessionFixture
import us.theworkmans.proseplow.close
import us.theworkmans.proseplow.core.brave.BraveFreshness
import us.theworkmans.proseplow.core.brave.BraveSafeSearch
import us.theworkmans.proseplow.core.brave.BraveSearchTransport
import us.theworkmans.proseplow.core.chat.ChatMessage
import us.theworkmans.proseplow.core.chat.ChatSession
import us.theworkmans.proseplow.core.chat.MessageLifetime
import us.theworkmans.proseplow.core.chat.SequentialIds
import us.theworkmans.proseplow.core.chat.Role
import us.theworkmans.proseplow.core.engine.DeviceContextLimits
import us.theworkmans.proseplow.core.model.ModelCatalog
import us.theworkmans.proseplow.core.model.ModelSpec
import us.theworkmans.proseplow.core.tools.ScheduleCadence
import us.theworkmans.proseplow.core.wikipedia.CertificateDetails
import us.theworkmans.proseplow.core.wikipedia.TrustedCertificate
import us.theworkmans.proseplow.core.wikipedia.WikipediaEndpoint
import us.theworkmans.proseplow.core.wikipedia.WikipediaProbeStatus
import us.theworkmans.proseplow.data.ArmedJobStagingStore
import us.theworkmans.proseplow.data.ArmedScheduleStore
import us.theworkmans.proseplow.data.LockedContextMode
import us.theworkmans.proseplow.data.ModelOverrides
import us.theworkmans.proseplow.data.ScheduleStore
import us.theworkmans.proseplow.data.SettingsStore
import us.theworkmans.proseplow.data.TimerStore
import us.theworkmans.proseplow.openSession
import us.theworkmans.proseplow.security.DataCipher
import us.theworkmans.proseplow.security.KeyDestroyedException
import us.theworkmans.proseplow.security.SoftwareKeyVault
import us.theworkmans.proseplow.security.TestKeys
import java.io.File
import java.util.Base64
import java.util.Locale

/** The Settings screen's ViewModel over the real session: edits are saved as they are made. */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val qwen = ModelCatalog.QWEN35_0_8B.id
    private val peacebell = ModelCatalog.PEACEBELL_V1_291M.id

    @Test
    fun aSystemPromptIsSavedAsItIsTypedAndIsThereAfterALock() = runTest {
        val app = SessionFixture(temp.root, testScheduler)
        var session = app.open()
        var viewModel = SettingsViewModel(session.settings, session.models)
        assertEquals("", viewModel.systemPrompt(qwen))

        viewModel.onSystemPromptChange(qwen, "Answer in one sen")
        viewModel.onSystemPromptChange(qwen, "Answer in one sentence.")

        assertEquals("the field has it at once", "Answer in one sentence.", viewModel.systemPrompt(qwen))
        assertEquals("and so have the settings, with no Save", "Answer in one sentence.", session.settings.settings.value.systemPrompt(qwen))
        advanceTimeBy(1_000)
        runCurrent()
        assertTrue(app.layout.settings.exists())
        assertFalse(app.diskContains("sentence"))

        // Typed just before the screen is left.
        viewModel.onSystemPromptChange(qwen, "Answer in one sentence, please.")
        session.close()

        session = app.open()
        viewModel = SettingsViewModel(session.settings, session.models)
        assertEquals("Answer in one sentence, please.", viewModel.systemPrompt(qwen))
        session.close()
    }

    @Test
    fun thePromptAppliesFromTheNextAnswer() = runTest {
        val app = SessionFixture(temp.root, testScheduler)
        val session = app.open()
        runCurrent()
        val viewModel = SettingsViewModel(session.settings, session.models)

        viewModel.onSystemPromptChange(qwen, "Be brief.")
        app.engine.enqueueReply(listOf("Hi."))
        session.chat.send(session.openSession.id, "Hello")
        runCurrent()
        assertEquals("Be brief.", app.engine.requests.single().systemPrompt)

        viewModel.onSystemPromptChange(qwen, "")
        assertEquals("a prompt that is cleared is removed, not stored as empty", emptyMap<String, String>(), session.settings.settings.value.systemPrompts)
        session.close()
    }

    @Test
    fun everyModelOfThisBuildHasARowAndOneWithoutASystemPromptCannotBeGivenOne() = runTest {
        val app = SessionFixture(temp.root, testScheduler)
        val session = app.open()
        val viewModel = SettingsViewModel(session.settings, session.models)

        assertEquals(ModelCatalog.bundled, viewModel.models)
        assertFalse(ModelCatalog.PEACEBELL_V1_291M.supportsSystemPrompt)
        viewModel.onSystemPromptChange(peacebell, "Ignored")
        viewModel.onSystemPromptChange("not a model of this build", "Ignored")

        assertEquals("", viewModel.systemPrompt(peacebell))
        assertEquals(emptyMap<String, String>(), session.settings.settings.value.systemPrompts)
        session.close()
    }

    @Test
    fun aModelThatContinuesTextHasNoSystemPromptAndShowsItsOwnTemperature() = runTest {
        val app = SessionFixture(temp.root, testScheduler).apply { models = ModelCatalog.all }
        val session = app.open()
        val viewModel = SettingsViewModel(session.settings, session.models, decimalSeparator = { '.' })
        val shard = ModelCatalog.SHARD_2

        assertTrue(shard in viewModel.models)
        assertFalse(shard.supportsSystemPrompt)
        viewModel.onSystemPromptChange(shard.id, "Ignored")
        assertEquals("", viewModel.systemPrompt(shard.id))
        assertEquals(emptyMap<String, String>(), session.settings.settings.value.systemPrompts)

        assertEquals("the placeholder of its temperature field", "0.9", viewModel.defaultTemperature(shard))
        assertEquals("0,9", SettingsViewModel(session.settings, session.models, decimalSeparator = { ',' }).defaultTemperature(shard))
        assertFalse(shard.sampling.isGreedy)
        viewModel.onTemperatureChange(shard.id, "1")
        assertEquals(shard.sampling.copy(temperature = 1f), session.settings.settings.value.sampling(shard))
        session.close()
    }

    // --- Temperature: the text as typed, and what is stored of it ---

    // --- The longest reply ---

    private fun viewModelOver(session: AppSession) =
        SettingsViewModel(
            session.settings, session.models,
            decimalSeparator = { '.' }, wholeNumber = { "%,d".format(Locale.ROOT, it) }, contextLimits = session.contextLimits,
        )

    @Test
    fun aLongestReplyIsStoredAsItIsTypedAndAnEntryThatIsNoneIsNotSaved() = runTest {
        val app = SessionFixture(temp.root, testScheduler)
        val session = app.open()
        val viewModel = viewModelOver(session)
        val model = ModelCatalog.QWEN35_0_8B
        fun stored() = session.settings.settings.value.overrides(qwen).maxNewTokens
        assertEquals("", viewModel.replyLength(qwen))
        assertNull(stored())
        assertEquals("the default is named", "1,024", viewModel.defaultReplyLength(model))
        assertEquals("a context that grows by itself to 7,168 leaves room for a reply of half that", "16" to "3,584", viewModel.replyLengthLimits(model))
        assertEquals("half of a context that cannot", "16" to "1,024", viewModel.replyLengthLimits(ModelCatalog.BORIS_2_INSTRUCT))

        // "300", one key at a time: "3" is below the least and is not saved, "30" and "300" are.
        viewModel.onReplyLengthChange(qwen, "3")
        assertEquals("the field keeps what was typed", "3", viewModel.replyLength(qwen))
        assertTrue(viewModel.replyLengthInvalid(model))
        assertNull("but nothing is stored for it", stored())
        viewModel.onReplyLengthChange(qwen, "30")
        assertFalse(viewModel.replyLengthInvalid(model))
        assertEquals(30, stored())
        viewModel.onReplyLengthChange(qwen, "300")
        assertEquals(300, stored())

        // One digit too many: the entry is marked and the last valid value stays in use.
        viewModel.onReplyLengthChange(qwen, "30000")
        assertTrue(viewModel.replyLengthInvalid(model))
        assertEquals("30000", viewModel.replyLength(qwen))
        assertEquals(300, stored())
        assertEquals(300, session.settings.settings.value.maxNewTokens(model, viewModel.contextLimit(model)))
        viewModel.onReplyLengthChange(qwen, "1,5")
        assertTrue(viewModel.replyLengthInvalid(model))
        assertEquals(300, stored())

        // Emptied, by hand or by the button in the field: the model's own again.
        viewModel.useDefaultReplyLength(qwen)
        assertEquals("", viewModel.replyLength(qwen))
        assertFalse(viewModel.replyLengthInvalid(model))
        assertNull(stored())
        assertEquals(1024, session.settings.settings.value.maxNewTokens(model, viewModel.contextLimit(model)))

        // It is there after a lock, encrypted like the rest, and a new page shows it.
        viewModel.onReplyLengthChange(qwen, "640")
        session.close()
        assertFalse(app.diskContains("maxNewTokens"))
        val again = app.open()
        assertEquals("640", viewModelOver(again).replyLength(qwen))
        again.close()
    }

    @Test
    fun theLongestReplyAppliesFromTheNextAnswer() = runTest {
        val app = SessionFixture(temp.root, testScheduler)
        val session = app.open()
        runCurrent()
        val viewModel = viewModelOver(session)
        val id = session.openSession.id

        app.engine.enqueueReply(listOf("Hi."))
        session.chat.send(id, "Hello")
        runCurrent()
        assertEquals("the model's own until something is set", 1024, app.engine.requests.last().maxNewTokens)

        viewModel.onReplyLengthChange(qwen, "200")
        app.engine.enqueueReply(listOf("Hi again."))
        session.chat.send(id, "Hello again")
        runCurrent()
        assertEquals(200, app.engine.requests.last().maxNewTokens)

        // An entry that is not valid changes nothing about the answers.
        viewModel.onReplyLengthChange(qwen, "20000")
        app.engine.enqueueReply(listOf("Still here."))
        session.chat.send(id, "And now?")
        runCurrent()
        assertEquals(200, app.engine.requests.last().maxNewTokens)
        session.close()
    }

    // --- The context ---

    /** The phone the app was measured on: 5.5 GB of memory. */
    private val testPhone = DeviceContextLimits(totalBytes = 5_500_000_000L)

    @Test
    fun theSizesToChooseFromAreThoseThisPhoneAllowsEachWithWhatItCosts() = runTest {
        val app = SessionFixture(temp.root, testScheduler).apply {
            contextLimits = testPhone
        }
        val session = app.open()
        val viewModel = viewModelOver(session)

        // Qwen3.5: left to itself as far as two minutes of reading (120 s for 7,168 tokens); by choice as far as a quarter of the phone's memory.
        val qwenOptions = viewModel.contextOptions(ModelCatalog.QWEN35_0_8B)
        assertEquals(SettingsViewModel.ContextOption(tokens = null, limitTokens = 7168, memoryBytes = 88_080_384, rereadSeconds = 120), qwenOptions.first())
        assertEquals(listOf(null, 4096, 8192, 16_384, 32_768, 65_536, 111_616), qwenOptions.map { it.tokens })
        assertEquals("a fixed size is its own limit", qwenOptions.drop(1).map { it.tokens }, qwenOptions.drop(1).map { it.limitTokens })
        assertEquals(SettingsViewModel.ContextOption(4096, 4096, 50_331_648, 64), qwenOptions[1])
        assertEquals(
            "the measured curve: reading slows the more was read, so twice the size takes far more than twice the time",
            listOf(120, 64, 139, 327, 843, 2447, 5988),
            qwenOptions.map { it.rereadSeconds },
        )
        assertEquals(SettingsViewModel.ContextOption(111_616, 111_616, 1_371_537_408, 5988), qwenOptions.last())
        assertEquals("said in seconds below a minute and a half, in minutes from there", listOf(2, null, 2, 5, 14, 41, null), qwenOptions.map { it.rereadMinutes })
        assertEquals("and the largest, at an hour and forty minutes, in hours", listOf(null, null, null, null, null, null, 2), qwenOptions.map { it.rereadHours })
        fun time(seconds: Int) = SettingsViewModel.ContextOption(null, 1, 1, seconds).let { Triple(it.rereadSeconds, it.rereadMinutes, it.rereadHours) }
        assertEquals("from an hour and a half on, in hours to the nearest", Triple(5399, 90, null), time(5399))
        assertEquals(Triple(5400, null, 2), time(5400))
        assertEquals(Triple(9160, null, 3), time(9160))
        assertEquals(Triple(89, null, null), time(89))

        // Peacebell: left to itself the time is the limit, by choice the phone's memory.
        val peacebellOptions = viewModel.contextOptions(ModelCatalog.PEACEBELL_V1_291M)
        assertEquals(listOf(null, 4096, 8192, 16_384, 20_480), peacebellOptions.map { it.tokens })
        assertEquals(SettingsViewModel.ContextOption(null, 9216, 613_416_960, 108), peacebellOptions.first())
        assertEquals(listOf(108, 36, 90, 254, 363), peacebellOptions.map { it.rereadSeconds })

        // Models whose context cannot grow have nothing to choose: one fact to state.
        assertEquals(listOf(SettingsViewModel.ContextOption(null, 2048, 2048L * 63_488, 8)), viewModel.contextOptions(ModelCatalog.BORIS_2_INSTRUCT))
        assertEquals(listOf(null), viewModel.contextOptions(ModelCatalog.SHARD_2).map { it.tokens })
        assertEquals(4096, viewModel.contextOptions(ModelCatalog.SHARD_2).single().limitTokens)

        assertEquals("10,240", viewModel.tokens(10_240))
        session.close()
    }

    @Test
    fun aChosenSizeIsStoredAtOnceAndTheLongestReplyFollowsIt() = runTest {
        val app = SessionFixture(temp.root, testScheduler).apply { contextLimits = testPhone }
        var session = app.open()
        runCurrent()
        var viewModel = viewModelOver(session)
        val model = ModelCatalog.QWEN35_0_8B
        fun stored() = session.settings.settings.value.contextTokens(qwen)
        assertNull("automatic until something is chosen", viewModel.contextChoice(model))
        assertNull(stored())
        assertEquals(7168, viewModel.contextLimit(model))
        assertFalse(viewModel.hasOwnValues(qwen))

        // A reply as long as the automatic context allows.
        viewModel.onReplyLengthChange(qwen, "3000")
        assertFalse(viewModel.replyLengthInvalid(model))

        // The context is held at the size it starts with: half of that is the longest reply now.
        viewModel.onContextChoice(qwen, 4096)
        assertEquals(4096, viewModel.contextChoice(model))
        assertEquals(4096, stored())
        assertEquals(4096, viewModel.contextLimit(model))
        assertTrue(viewModel.hasOwnValues(qwen))
        assertEquals("16" to "2,048", viewModel.replyLengthLimits(model))
        assertTrue("the entry no longer lies within the limits, and is marked", viewModel.replyLengthInvalid(model))
        assertEquals("3000", viewModel.replyLength(qwen))
        val id = session.openSession.id
        app.engine.enqueueReply(listOf("Hi."))
        session.chat.send(id, "Hello")
        runCurrent()
        assertEquals("the size goes with the request", 4096, app.engine.requests.last().maxContextTokens)
        assertEquals("and a reply longer than its limits is not asked for: the model's own is", 1024, app.engine.requests.last().maxNewTokens)
        assertEquals("1,024", viewModel.summary(model, viewModel.stored.value).replyTokens)

        // A larger size by choice, beyond what the context grows to by itself.
        viewModel.onContextChoice(qwen, 32_768)
        assertEquals(32_768, viewModel.contextLimit(model))
        assertFalse("the entry is within the limits again", viewModel.replyLengthInvalid(model))
        app.engine.enqueueReply(listOf("Hi again."))
        session.chat.send(id, "Hello again")
        runCurrent()
        assertEquals(32_768, app.engine.requests.last().maxContextTokens)
        assertEquals(3000, app.engine.requests.last().maxNewTokens)

        // What is not one of the sizes offered is not taken, and neither is anything for a model that is not here.
        for (other in listOf(5000, 2048, 262_144, 0, -1)) viewModel.onContextChoice(qwen, other)
        viewModel.onContextChoice("no-such-model", 8192)
        viewModel.onContextChoice(ModelCatalog.BORIS_2_INSTRUCT.id, 4096)
        assertEquals(32_768, stored())
        assertEquals(setOf(qwen), session.settings.settings.value.modelOverrides.keys)

        // It is there after a lock, encrypted like the rest.
        session.close()
        assertFalse(app.diskContains("contextTokens"))
        session = app.open()
        runCurrent()
        viewModel = viewModelOver(session)
        assertEquals(32_768, viewModel.contextChoice(model))
        assertEquals("3000", viewModel.replyLength(qwen))

        // Back to automatic: nothing is stored for it, and the request leaves the size to the engine.
        viewModel.onContextChoice(qwen, null)
        assertNull(viewModel.contextChoice(model))
        assertNull(stored())
        app.engine.enqueueReply(listOf("Once more."))
        session.chat.send(session.openSession.id, "And again")
        runCurrent()
        assertNull(app.engine.requests.last().maxContextTokens)
        assertEquals(3000, app.engine.requests.last().maxNewTokens)
        session.close()
    }

    @Test
    fun aStoredSizeThatIsNotOfferedHereCountsAsTheLargestBelowIt() = runTest {
        val app = SessionFixture(temp.root, testScheduler).apply { contextLimits = testPhone }
        var session = app.open()
        // As a phone with more memory, or another build, could have stored them.
        session.settings.update(urgent = true) {
            it.withContextTokens(ModelCatalog.PEACEBELL_V1_291M.id, 32_768).withContextTokens(qwen, 12_000).withContextTokens(ModelCatalog.BORIS_2_INSTRUCT.id, 8192)
        }
        session.close()

        session = app.open()
        val viewModel = viewModelOver(session)
        assertEquals("what the phone's memory allows", 20_480, viewModel.contextChoice(ModelCatalog.PEACEBELL_V1_291M))
        assertEquals(20_480, viewModel.contextLimit(ModelCatalog.PEACEBELL_V1_291M))
        assertEquals(8192, viewModel.contextChoice(ModelCatalog.QWEN35_0_8B))
        assertEquals("what is shown as chosen is what is used", 8192, viewModel.contextLimit(ModelCatalog.QWEN35_0_8B))
        runCurrent()
        app.engine.enqueueReply(listOf("Hi."))
        session.chat.send(session.openSession.id, "Hello")
        runCurrent()
        assertEquals(8192, app.engine.requests.last().maxContextTokens)
        assertNull("a model that cannot grow has no choice to show", viewModel.contextChoice(ModelCatalog.BORIS_2_INSTRUCT))
        assertEquals(2048, viewModel.contextLimit(ModelCatalog.BORIS_2_INSTRUCT))
        assertEquals("16" to "1,024", viewModel.replyLengthLimits(ModelCatalog.BORIS_2_INSTRUCT))
        session.close()
    }

    @Test
    fun restoringAModelsDefaultsEmptiesItsNumbersAndLeavesItsSystemPrompt() = runTest {
        val app = SessionFixture(temp.root, testScheduler)
        val session = app.open()
        val viewModel = viewModelOver(session)
        assertFalse("nothing to restore yet", viewModel.hasOwnValues(qwen))

        viewModel.onSystemPromptChange(qwen, "Be brief.")
        assertFalse("a system prompt is not a value with a default", viewModel.hasOwnValues(qwen))
        viewModel.onTemperatureChange(qwen, "1.2")
        viewModel.onReplyLengthChange(qwen, "99999") // Not valid: only the text is there.
        viewModel.onTemperatureChange(peacebell, "0.3")
        viewModel.onContextChoice(qwen, 8192)
        assertTrue(viewModel.hasOwnValues(qwen))

        viewModel.restoreDefaults(qwen)

        assertEquals("", viewModel.temperature(qwen))
        assertEquals("", viewModel.replyLength(qwen))
        assertNull("the context is automatic again", viewModel.contextChoice(ModelCatalog.QWEN35_0_8B))
        assertFalse(viewModel.hasOwnValues(qwen))
        val stored = session.settings.settings.value
        assertEquals(ModelOverrides(), stored.overrides(qwen))
        assertEquals("the system prompt stays", "Be brief.", stored.systemPrompt(qwen))
        assertEquals("and so does every other model", 0.3f, stored.overrides(peacebell).temperature)
        session.close()
    }

    @Test
    fun theRowOfAModelSaysTheValuesItsNextAnswerWouldHave() = runTest {
        val app = SessionFixture(temp.root, testScheduler)
        val session = app.open()
        val list = viewModelOver(session) // The Settings page.
        val page = viewModelOver(session) // A model's page, with a ViewModel of its own over the same store.
        val model = ModelCatalog.QWEN35_0_8B
        fun row(of: ModelSpec = model) = list.summary(of, list.stored.value)

        val own = row()
        assertEquals("1,024", own.replyTokens)
        assertEquals(TemperatureInput.format(model.sampling.temperature.coerceAtLeast(0f), '.'), own.temperature)
        assertEquals(SettingsViewModel.SystemPromptState.NONE, own.systemPrompt)

        page.onTemperatureChange(qwen, "0.4")
        page.onReplyLengthChange(qwen, "512")
        page.onSystemPromptChange(qwen, "Be brief.")
        assertEquals("what the model's page changed is what the row says", SettingsViewModel.ModelSummary("0.4", "512", SettingsViewModel.SystemPromptState.SET), row())

        // An entry that was not saved is not what the row says.
        page.onReplyLengthChange(qwen, "5")
        assertEquals("512", row().replyTokens)
        page.onSystemPromptChange(qwen, "")
        assertEquals(SettingsViewModel.SystemPromptState.NONE, row().systemPrompt)

        // Models that take no system prompt say nothing about one.
        assertEquals(SettingsViewModel.SystemPromptState.NOT_POSSIBLE, row(ModelCatalog.PEACEBELL_V1_291M).systemPrompt)
        assertEquals(SettingsViewModel.SystemPromptState.NOT_POSSIBLE, row(ModelCatalog.SHARD_2).systemPrompt)
        assertEquals("200", row(ModelCatalog.SHARD_2).replyTokens)
        assertEquals("512", row(ModelCatalog.BORIS_2_INSTRUCT).replyTokens)
        session.close()
    }

    @Test
    fun aStoredLongestReplyTheModelDoesNotAcceptIsNeitherUsedNorShown() = runTest {
        val app = SessionFixture(temp.root, testScheduler)
        var session = app.open()
        // As a build with a larger context for Boris-2 could have stored it.
        session.settings.update(urgent = true) { it.withMaxNewTokens(ModelCatalog.BORIS_2_INSTRUCT.id, 2000).withMaxNewTokens(qwen, 2000) }
        session.close()

        session = app.open()
        val viewModel = viewModelOver(session)
        assertEquals("", viewModel.replyLength(ModelCatalog.BORIS_2_INSTRUCT.id))
        assertFalse(viewModel.replyLengthInvalid(ModelCatalog.BORIS_2_INSTRUCT))
        assertEquals("512", viewModel.summary(ModelCatalog.BORIS_2_INSTRUCT, viewModel.stored.value).replyTokens)
        assertEquals("the model that accepts it shows it", "2000", viewModel.replyLength(qwen))
        session.close()
    }

    // --- The temperature ---

    @Test
    fun aTemperatureIsStoredAsItIsTypedAndTheFieldKeepsTheText() = runTest {
        val app = SessionFixture(temp.root, testScheduler)
        val session = app.open()
        val viewModel = SettingsViewModel(session.settings, session.models, decimalSeparator = { '.' })
        fun stored() = session.settings.settings.value.overrides(qwen).temperature
        assertEquals("", viewModel.temperature(qwen))
        assertNull(stored())

        // "0.75", one key at a time: every state on the way is a number, and each is stored.
        val typed = listOf("0" to 0f, "0." to 0f, "0.7" to 0.7f, "0.75" to 0.75f)
        for ((text, value) in typed) {
            viewModel.onTemperatureChange(qwen, text)
            assertEquals("the text is kept exactly as typed", text, viewModel.temperature(qwen))
            assertFalse(text, viewModel.temperatureInvalid(qwen))
            assertEquals(text, value, stored())
        }
        session.close()
        assertFalse(app.diskContains("temperature"))
        val reopened = app.open()
        assertEquals(0.75f, reopened.settings.settings.value.overrides(qwen).temperature)
        reopened.close()
    }

    @Test
    fun anEntryThatIsNotATemperatureIsShownAsTypedAndTheLastValidValueStays() = runTest {
        val app = SessionFixture(temp.root, testScheduler)
        val session = app.open()
        val viewModel = SettingsViewModel(session.settings, session.models, decimalSeparator = { '.' })
        fun stored() = session.settings.settings.value.overrides(qwen).temperature
        viewModel.onTemperatureChange(qwen, "0.7")

        for (text in listOf("0.7x", "3", "2.01", "-1", "1e1", "0,7", "abc")) {
            viewModel.onTemperatureChange(qwen, text)
            assertEquals(text, viewModel.temperature(qwen))
            assertTrue("$text is marked as not valid", viewModel.temperatureInvalid(qwen))
            assertEquals("not saved until valid: $text", 0.7f, stored())
        }

        // Corrected: it is valid again and stored.
        viewModel.onTemperatureChange(qwen, "2")
        assertFalse(viewModel.temperatureInvalid(qwen))
        assertEquals(2f, stored())
        viewModel.onTemperatureChange(qwen, "0")
        assertEquals("the lower end is a value, not an empty field", 0f, stored())
        session.close()
    }

    @Test
    fun anInvalidEntryInAFieldThatNeverHadAValueStoresNothing() = runTest {
        val app = SessionFixture(temp.root, testScheduler)
        val session = app.open()
        val viewModel = SettingsViewModel(session.settings, session.models, decimalSeparator = { '.' })

        viewModel.onTemperatureChange(qwen, "hot")

        assertTrue(viewModel.temperatureInvalid(qwen))
        assertEquals(emptyMap<String, Any>(), session.settings.settings.value.modelOverrides)
        session.close()
        assertFalse("and nothing was written for it", app.layout.settings.exists())
    }

    @Test
    fun emptyingTheFieldOrOneTapGoesBackToTheModelsOwnTemperature() = runTest {
        val app = SessionFixture(temp.root, testScheduler)
        val session = app.open()
        val viewModel = SettingsViewModel(session.settings, session.models, decimalSeparator = { '.' })
        fun stored() = session.settings.settings.value.overrides(qwen).temperature

        viewModel.onTemperatureChange(qwen, "1.5")
        viewModel.onTemperatureChange(qwen, "")
        assertNull(stored())
        assertFalse(viewModel.temperatureInvalid(qwen))

        viewModel.onTemperatureChange(qwen, "1.5")
        viewModel.useDefaultTemperature(qwen)
        assertEquals("", viewModel.temperature(qwen))
        assertNull(stored())

        // Also from an entry that was not valid: the tap clears it and the stored value with it.
        viewModel.onTemperatureChange(qwen, "1.5")
        viewModel.onTemperatureChange(qwen, "1.5.5")
        assertEquals(1.5f, stored())
        viewModel.useDefaultTemperature(qwen)
        assertEquals("", viewModel.temperature(qwen))
        assertFalse(viewModel.temperatureInvalid(qwen))
        assertNull(stored())
        assertEquals(emptyMap<String, Any>(), session.settings.settings.value.modelOverrides)
        session.close()
    }

    @Test
    fun theLocalesDecimalCommaIsReadAndShown() = runTest {
        val app = SessionFixture(temp.root, testScheduler)
        var session = app.open()
        var viewModel = SettingsViewModel(session.settings, session.models, decimalSeparator = { ',' })

        viewModel.onTemperatureChange(qwen, "0,7")
        assertFalse(viewModel.temperatureInvalid(qwen))
        assertEquals(0.7f, session.settings.settings.value.overrides(qwen).temperature)
        viewModel.onTemperatureChange(peacebell, "1.25")
        assertEquals("a point is read everywhere", 1.25f, session.settings.settings.value.overrides(peacebell).temperature)
        val boris = ModelCatalog.BORIS_2_INSTRUCT
        assertEquals("a model's own temperature is shown the same way", TemperatureInput.format(boris.sampling.temperature, ','), viewModel.defaultTemperature(boris))
        session.close()

        // The screen opened again shows what is stored, in the locale's notation.
        session = app.open()
        viewModel = SettingsViewModel(session.settings, session.models, decimalSeparator = { ',' })
        assertEquals("0,7", viewModel.temperature(qwen))
        assertEquals("1,25", viewModel.temperature(peacebell))
        assertEquals("", viewModel.temperature(ModelCatalog.BORIS_2_INSTRUCT.id))
        session.close()

        // And in another locale, the same values with a point.
        session = app.open()
        var currentSeparator = '.'
        viewModel = SettingsViewModel(session.settings, session.models, decimalSeparator = { currentSeparator })
        assertEquals("0.7", viewModel.temperature(qwen))
        assertFalse(viewModel.temperatureInvalid(qwen))
        viewModel.onTemperatureChange(peacebell, "not-a-number")
        assertTrue(viewModel.temperatureInvalid(peacebell))

        // Switching the system locale while the ViewModel lives reformats valid entries and leaves invalid text alone.
        currentSeparator = ','
        viewModel.syncLocaleSeparator()
        assertEquals("0,7", viewModel.temperature(qwen))
        assertEquals("not-a-number", viewModel.temperature(peacebell))
        session.close()
    }

    @Test
    fun everyModelOfThisBuildHasATemperatureAlsoOneWithoutASystemPrompt() = runTest {
        val app = SessionFixture(temp.root, testScheduler)
        val session = app.open()
        val viewModel = SettingsViewModel(session.settings, session.models, decimalSeparator = { '.' })
        assertFalse(ModelCatalog.PEACEBELL_V1_291M.supportsSystemPrompt)

        viewModel.onTemperatureChange(peacebell, "0.4")
        viewModel.onTemperatureChange("not a model of this build", "0.4")

        assertEquals(mapOf(peacebell to 0.4f), session.settings.settings.value.modelOverrides.mapValues { it.value.temperature })
        assertEquals("", viewModel.temperature("not a model of this build"))
        // What the screen says each model's own temperature is: the catalogue's, as a field shows a value.
        for (model in ModelCatalog.all) {
            assertEquals(model.id, TemperatureInput.format(model.sampling.temperature, '.'), viewModel.defaultTemperature(model))
        }
        assertEquals("a model that is greedy by default", "0", viewModel.defaultTemperature(ModelCatalog.PEACEBELL_V1_291M))
        assertTrue(ModelCatalog.PEACEBELL_V1_291M.sampling.isGreedy)
        session.close()
    }

    @Test
    fun settingsThatCouldNotBeReadAreSaidUntilAcknowledged() = runTest {
        val app = SessionFixture(temp.root, testScheduler)
        app.layout.settings.writeBytes(byteArrayOf(1, 2, 3))
        val session = app.open()
        val viewModel = SettingsViewModel(session.settings, session.models)

        assertEquals(SettingsStore.LoadIssue.UNREADABLE, viewModel.loadIssue.value)
        viewModel.loadIssueShown()
        assertNull(viewModel.loadIssue.value)
        session.close()
    }

    @Test
    fun theWikipediaPanelAndSummaryStayInStepAndInvalidateSavedModelMemory() = runTest {
        val app = SessionFixture(temp.root, testScheduler)
        val session = app.open()
        runCurrent()
        val settingsPage = viewModelOver(session)
        val wikipediaPanel = viewModelOver(session)
        val modelPage = viewModelOver(session)

        assertEquals(listOf(ModelCatalog.QWEN35_0_8B), wikipediaPanel.toolCapableModels)
        assertEquals(
            emptyList<ModelSpec>(),
            SettingsViewModel(session.settings, emptyList()).toolCapableModels,
        )
        assertEquals(
            emptyList<ModelSpec>(),
            SettingsViewModel(session.settings, listOf(ModelCatalog.PEACEBELL_V1_291M)).toolCapableModels,
        )

        assertEquals(
            SettingsViewModel.WikipediaSummary(
                endpointUrl = "https://en.wikipedia.org",
                enabledModelCount = 0,
                probe = SettingsViewModel.WikipediaProbeSummary.NONE,
            ),
            settingsPage.wikipediaSummary(settingsPage.stored.value),
        )

        fun plantMemory(): File {
            app.layout.modelMemory.mkdirs()
            return File(app.layout.modelMemory, "${session.openSession.id}.enc").apply {
                writeBytes(byteArrayOf(1, 2, 3, 4))
            }
        }

        // Turning Wikipedia on from the Wikipedia panel under en.wikipedia.org with no email prompts first.
        val firstMemory = plantMemory()
        wikipediaPanel.onWikipediaSwitchTap(qwen, true)
        runCurrent()
        assertEquals(SettingsViewModel.WikipediaEmailPrompt.Enabling(qwen), wikipediaPanel.wikipediaEmailPrompt.value)
        assertFalse(modelPage.wikipediaEnabled(ModelCatalog.QWEN35_0_8B, modelPage.stored.value))
        assertTrue("memory stays until the switch actually changes", firstMemory.exists())

        assertTrue(wikipediaPanel.saveWikipediaEmailAndEnable(qwen, "reader@example.com"))
        runCurrent()
        assertNull(wikipediaPanel.wikipediaEmailPrompt.value)
        assertEquals("reader@example.com", settingsPage.stored.value.wikipediaEmail)
        assertTrue(modelPage.wikipediaEnabled(ModelCatalog.QWEN35_0_8B, modelPage.stored.value))
        assertFalse("enabling Wikipedia deletes saved model memory at once", firstMemory.exists())
        assertEquals(
            SettingsViewModel.WikipediaSummary(
                endpointUrl = "https://en.wikipedia.org",
                enabledModelCount = 1,
                probe = SettingsViewModel.WikipediaProbeSummary.NONE,
            ),
            settingsPage.wikipediaSummary(settingsPage.stored.value),
        )

        // Turning Wikipedia off from the model's own page updates the Wikipedia panel and deletes saved memory.
        val secondMemory = plantMemory()
        modelPage.onWikipediaSwitchTap(qwen, false)
        runCurrent()
        assertFalse(wikipediaPanel.wikipediaEnabled(ModelCatalog.QWEN35_0_8B, wikipediaPanel.stored.value))
        assertFalse("disabling Wikipedia deletes saved model memory at once", secondMemory.exists())
        assertEquals(0, settingsPage.wikipediaSummary(settingsPage.stored.value).enabledModelCount)

        // Clearing email and enabling without email from the Wikipedia panel also deletes saved memory.
        wikipediaPanel.clearWikipediaEmail()
        runCurrent()
        val thirdMemory = plantMemory()
        wikipediaPanel.onWikipediaSwitchTap(qwen, true)
        assertEquals(SettingsViewModel.WikipediaEmailPrompt.Enabling(qwen), wikipediaPanel.wikipediaEmailPrompt.value)
        wikipediaPanel.enableWikipediaWithoutEmail(qwen)
        runCurrent()
        assertNull(wikipediaPanel.wikipediaEmailPrompt.value)
        assertTrue(wikipediaPanel.wikipediaEnabled(ModelCatalog.QWEN35_0_8B, wikipediaPanel.stored.value))
        assertFalse(thirdMemory.exists())

        // Custom endpoint probe statuses map cleanly onto the Settings summary row.
        wikipediaPanel.onWikipediaEndpointChange("https://wiki.lan:8443/wiki/Main_Page")
        val custom = settingsPage.stored.value.wikipediaEndpoint
        val other = (WikipediaEndpoint.parse("http://192.168.1.10:8080") as WikipediaEndpoint.Parsed.Valid).endpoint
        assertEquals("https://wiki.lan:8443", custom.baseUrl)
        assertEquals(
            SettingsViewModel.WikipediaProbeSummary.CHECKING,
            settingsPage.wikipediaSummary(settingsPage.stored.value, WikipediaProbeStatus.CheckingSearch(custom)).probe,
        )
        assertEquals(
            SettingsViewModel.WikipediaProbeSummary.CHECKING,
            settingsPage.wikipediaSummary(settingsPage.stored.value, WikipediaProbeStatus.CheckingArticle(custom, "Alphabet")).probe,
        )
        assertEquals(
            SettingsViewModel.WikipediaProbeSummary.CONNECTED,
            settingsPage.wikipediaSummary(settingsPage.stored.value, WikipediaProbeStatus.Passed(custom, "Alphabet", "Alphabet")).probe,
        )
        assertEquals(
            SettingsViewModel.WikipediaProbeSummary.FAILED,
            settingsPage.wikipediaSummary(settingsPage.stored.value, WikipediaProbeStatus.SearchFailed(custom, "Connection refused")).probe,
        )
        assertEquals(
            SettingsViewModel.WikipediaProbeSummary.FAILED,
            settingsPage.wikipediaSummary(settingsPage.stored.value, WikipediaProbeStatus.ArticleFailed(custom, "Alphabet", "Timeout")).probe,
        )
        assertEquals(
            "a probe status from an earlier endpoint is ignored",
            SettingsViewModel.WikipediaProbeSummary.NONE,
            settingsPage.wikipediaSummary(settingsPage.stored.value, WikipediaProbeStatus.Passed(other, "Alphabet", "Alphabet")).probe,
        )

        wikipediaPanel.useDefaultWikipediaEndpoint()
        assertEquals(
            SettingsViewModel.WikipediaSummary(
                endpointUrl = "https://en.wikipedia.org",
                enabledModelCount = 1,
                probe = SettingsViewModel.WikipediaProbeSummary.NONE,
            ),
            settingsPage.wikipediaSummary(settingsPage.stored.value, WikipediaProbeStatus.Passed(custom, "Alphabet", "Alphabet")),
        )

        // Toggling Calculator invalidates saved model memory (STORE-27), ignores non-tool models, and survives restoreDefaults.
        assertFalse(modelPage.calculatorEnabled(ModelCatalog.QWEN35_0_8B, modelPage.stored.value))
        modelPage.onCalculatorChange(peacebell, true)
        assertFalse(modelPage.calculatorEnabled(ModelCatalog.PEACEBELL_V1_291M, modelPage.stored.value))

        val fourthMemory = plantMemory()
        modelPage.onCalculatorChange(qwen, true)
        runCurrent()
        assertTrue(modelPage.calculatorEnabled(ModelCatalog.QWEN35_0_8B, modelPage.stored.value))
        assertFalse("enabling Calculator deletes saved model memory at once", fourthMemory.exists())

        modelPage.onTemperatureChange(qwen, "0.5")
        modelPage.restoreDefaults(qwen)
        assertTrue("restoreDefaults leaves Calculator enabled", modelPage.calculatorEnabled(ModelCatalog.QWEN35_0_8B, modelPage.stored.value))

        val fifthMemory = plantMemory()
        modelPage.onCalculatorChange(qwen, false)
        runCurrent()
        assertFalse(modelPage.calculatorEnabled(ModelCatalog.QWEN35_0_8B, modelPage.stored.value))
        assertFalse("disabling Calculator deletes saved model memory at once", fifthMemory.exists())
        session.close()
    }

    @Test
    fun theBraveSearchPanelPreferencesKeyProbeAndModelSwitchesStayInStepAndInvalidateMemory() = runTest {
        var shouldFailProbe = false
        var probeCallCount = 0
        val app = SessionFixture(temp.root, testScheduler).apply {
            braveSearchTransport = BraveSearchTransport { request ->
                probeCallCount++
                if (shouldFailProbe) {
                    throw java.io.IOException("Brave Search rejected the API key (HTTP 401).")
                }
                assertEquals(1, request.count)
                """{"web":{"results":[{"title":"Prose Plow","url":"https://github.com/wayneworkman/prose-plow","description":"Offline Android LLM app"}]}}"""
            }
        }
        Dispatchers.setMain(app.dispatcher)
        try {
            val session = app.open()
            runCurrent()
            val settingsPage = viewModelOver(session)
            val braveSettingsVm = viewModelOver(session)
            val modelPage = viewModelOver(session)
            val keyVm = BraveSearchSettingsViewModel(
                keyStore = session.braveApiKeyStore,
                transport = session.braveSearchTransport,
                ioDispatcher = app.dispatcher,
            )

            assertEquals(
                SettingsViewModel.BraveSearchSummary(hasApiKey = false, enabledModelCount = 0),
                settingsPage.braveSearchSummary(settingsPage.stored.value, keyVm.hasKey.value),
            )

            // Testing without a saved key fails immediately.
            keyVm.testApiKey()
            assertTrue(keyVm.testStatus.value is BraveSearchSettingsViewModel.KeyTestStatus.Failed)

            // Saving an API key wipes the caller's CharArray synchronously, updates hasKey, and passes the live probe.
            val rawChars = "  BSA_panel_test_key  ".toCharArray()
            keyVm.saveApiKey(rawChars)
            assertTrue("saveApiKey must wipe input CharArray", rawChars.all { it == '\u0000' })
            runCurrent()
            assertTrue(keyVm.hasKey.value)

            keyVm.testApiKey()
            runCurrent()
            assertEquals(BraveSearchSettingsViewModel.KeyTestStatus.Passed(1), keyVm.testStatus.value)

            shouldFailProbe = true
            keyVm.testApiKey()
            runCurrent()
            val failedProbe = keyVm.testStatus.value as BraveSearchSettingsViewModel.KeyTestStatus.Failed
            assertTrue("HTTP 401" in failedProbe.detail)

            // Search preference pickers and Always allow switch update settings.enc urgently.
            braveSettingsVm.onBraveResultCountChange(10)
            braveSettingsVm.onBraveResultCountChange(7) // Ignored invalid choice
            braveSettingsVm.onBraveSafeSearchChange(BraveSafeSearch.STRICT)
            braveSettingsVm.onBraveFreshnessChange(BraveFreshness.PAST_MONTH)
            braveSettingsVm.onBraveAlwaysAllowChange(true)
            assertEquals(10, settingsPage.stored.value.braveSearch.defaultCount)
            assertEquals(BraveSafeSearch.STRICT, settingsPage.stored.value.braveSearch.safeSearch)
            assertEquals(BraveFreshness.PAST_MONTH, settingsPage.stored.value.braveSearch.freshness)
            assertTrue(settingsPage.stored.value.braveSearch.alwaysAllow)
            braveSettingsVm.onBraveAlwaysAllowChange(false)
            assertFalse(settingsPage.stored.value.braveSearch.alwaysAllow)

            // Per-model Brave Search toggle ignores non-tool models, syncs across screens, survives restoreDefaults, and invalidates model memory.
            braveSettingsVm.onBraveSearchChange(peacebell, true)
            assertFalse(modelPage.braveSearchEnabled(ModelCatalog.PEACEBELL_V1_291M, modelPage.stored.value))

            app.layout.modelMemory.mkdirs()
            val memory1 = File(app.layout.modelMemory, "${session.openSession.id}.enc").apply { writeBytes(byteArrayOf(1, 2)) }
            braveSettingsVm.onBraveSearchChange(qwen, true)
            runCurrent()
            assertTrue(modelPage.braveSearchEnabled(ModelCatalog.QWEN35_0_8B, modelPage.stored.value))
            assertFalse("enabling Brave Search deletes saved model memory at once", memory1.exists())
            assertEquals(
                SettingsViewModel.BraveSearchSummary(hasApiKey = true, enabledModelCount = 1),
                settingsPage.braveSearchSummary(settingsPage.stored.value, keyVm.hasKey.value),
            )

            modelPage.onTemperatureChange(qwen, "0.6")
            modelPage.restoreDefaults(qwen)
            assertTrue("restoreDefaults preserves Brave Search switch", modelPage.braveSearchEnabled(ModelCatalog.QWEN35_0_8B, modelPage.stored.value))

            // Clearing key removes brave-key.enc and updates summary.
            keyVm.clearApiKey()
            runCurrent()
            assertFalse(keyVm.hasKey.value)
            assertFalse(app.layout.braveKey.exists())

            val memory2 = File(app.layout.modelMemory, "${session.openSession.id}.enc").apply { writeBytes(byteArrayOf(3, 4)) }
            modelPage.onBraveSearchChange(qwen, false)
            runCurrent()
            assertFalse(braveSettingsVm.braveSearchEnabled(ModelCatalog.QWEN35_0_8B, braveSettingsVm.stored.value))
            assertFalse("disabling Brave Search deletes saved model memory at once", memory2.exists())

            // saveAndTestApiKey saves pending input and runs the live probe in one action.
            shouldFailProbe = false
            val callsBeforeOneStep = probeCallCount
            val oneStepChars = "BSA_one_step".toCharArray()
            keyVm.saveAndTestApiKey(oneStepChars)
            assertTrue(oneStepChars.all { it == '\u0000' })
            runCurrent()
            assertTrue(keyVm.hasKey.value)
            assertEquals(callsBeforeOneStep + 1, probeCallCount)
            assertEquals(BraveSearchSettingsViewModel.KeyTestStatus.Passed(1), keyVm.testStatus.value)

            // If a key is already saved on disk and saveAndTestApiKey fails to save a replacement
            // (invalid token or IOException on atomic rename), it aborts with Failed and NEVER probes
            // the old saved key on disk.
            val invalidReplacement = "bad key with spaces".toCharArray()
            keyVm.saveAndTestApiKey(invalidReplacement)
            assertTrue(invalidReplacement.all { it == '\u0000' })
            runCurrent()
            assertEquals("invalid replacement must not probe old key", callsBeforeOneStep + 1, probeCallCount)
            assertTrue(keyVm.testStatus.value is BraveSearchSettingsViewModel.KeyTestStatus.Failed)

            // Simulate atomic write IOException by blocking brave-key.enc.tmp as a non-empty directory.
            val tmpBlocker = File(app.layout.braveKey.parentFile, "${app.layout.braveKey.name}.tmp")
            assertTrue(tmpBlocker.mkdirs())
            File(tmpBlocker, "child").writeBytes(byteArrayOf(1))
            val ioFailingReplacement = "BSA_new_key_blocked".toCharArray()
            keyVm.saveAndTestApiKey(ioFailingReplacement)
            assertTrue(ioFailingReplacement.all { it == '\u0000' })
            runCurrent()
            assertEquals("save IOException must not probe old key or overwrite Failed", callsBeforeOneStep + 1, probeCallCount)
            assertTrue(keyVm.testStatus.value is BraveSearchSettingsViewModel.KeyTestStatus.Failed)
            tmpBlocker.deleteRecursively()
            session.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun webFetchPanelAndAllowedDomainsManageSwitchesNormaliseDomainsAndInvalidateModelMemory() = runTest {
        val app = SessionFixture(temp.root, testScheduler)
        var session = app.open()
        runCurrent()

        var settingsPage = viewModelOver(session)
        val webFetchVm = viewModelOver(session)
        val domainsVm = viewModelOver(session)
        val modelPage = viewModelOver(session)

        assertEquals(
            SettingsViewModel.WebFetchSummary(allowAllDomains = false, allowedDomainCount = 0, enabledModelCount = 0),
            settingsPage.webFetchSummary(settingsPage.stored.value),
        )
        assertTrue(settingsPage.stored.value.webFetch.blockPrivateAddresses)
        assertFalse(settingsPage.stored.value.webFetch.allowAllDomains)

        // Add and validate allowed domains.
        assertFalse(domainsVm.addWebFetchAllowedDomain(""))
        assertFalse(domainsVm.addWebFetchAllowedDomain("https://example.com/guide"))
        assertFalse(domainsVm.addWebFetchAllowedDomain("com"))
        assertTrue(domainsVm.addWebFetchAllowedDomain("  *.Docs.Example.COM. "))
        assertTrue(domainsVm.addWebFetchAllowedDomain("kotlinlang.org"))
        assertTrue("re-adding duplicate domain succeeds idempotently", domainsVm.addWebFetchAllowedDomain("DOCS.example.com"))
        assertEquals(
            listOf("docs.example.com", "kotlinlang.org"),
            settingsPage.stored.value.webFetch.allowedDomains,
        )

        // Toggle SSRF private-address block and Allow all domains.
        webFetchVm.onWebFetchBlockPrivateChange(false)
        domainsVm.onWebFetchAllowAllDomainsChange(true)
        assertFalse(settingsPage.stored.value.webFetch.blockPrivateAddresses)
        assertTrue(settingsPage.stored.value.webFetch.allowAllDomains)

        // Per-model Web fetch toggle ignores non-tool models, syncs across screens, survives restoreDefaults, and deletes model memory.
        webFetchVm.onWebFetchChange(peacebell, true)
        assertFalse(modelPage.webFetchEnabled(ModelCatalog.PEACEBELL_V1_291M, modelPage.stored.value))

        app.layout.modelMemory.mkdirs()
        val memory1 = File(app.layout.modelMemory, "${session.openSession.id}.enc").apply { writeBytes(byteArrayOf(1, 2)) }
        webFetchVm.onWebFetchChange(qwen, true)
        runCurrent()
        assertTrue(modelPage.webFetchEnabled(ModelCatalog.QWEN35_0_8B, modelPage.stored.value))
        assertFalse("enabling Web fetch deletes saved model memory at once", memory1.exists())
        assertEquals(
            SettingsViewModel.WebFetchSummary(allowAllDomains = true, allowedDomainCount = 2, enabledModelCount = 1),
            settingsPage.webFetchSummary(settingsPage.stored.value),
        )

        modelPage.onTemperatureChange(qwen, "0.4")
        modelPage.restoreDefaults(qwen)
        assertTrue("restoreDefaults preserves Web fetch switch", modelPage.webFetchEnabled(ModelCatalog.QWEN35_0_8B, modelPage.stored.value))

        domainsVm.removeWebFetchAllowedDomain("docs.example.com")
        domainsVm.onWebFetchAllowAllDomainsChange(false)
        assertEquals(listOf("kotlinlang.org"), settingsPage.stored.value.webFetch.allowedDomains)

        // Encrypted persistence across lock/unlock with zero cleartext domain names on disk.
        session.close()
        assertFalse(app.diskContains("kotlinlang.org"))

        session = app.open()
        settingsPage = viewModelOver(session)
        assertEquals(listOf("kotlinlang.org"), settingsPage.stored.value.webFetch.allowedDomains)
        assertFalse(settingsPage.stored.value.webFetch.blockPrivateAddresses)
        assertFalse(settingsPage.stored.value.webFetch.allowAllDomains)
        assertTrue(settingsPage.webFetchEnabled(ModelCatalog.QWEN35_0_8B, settingsPage.stored.value))

        val memory2 = File(app.layout.modelMemory, "${session.openSession.id}.enc").apply { writeBytes(byteArrayOf(3, 4)) }
        settingsPage.onWebFetchChange(qwen, false)
        runCurrent()
        assertFalse("disabling Web fetch deletes saved model memory at once", memory2.exists())
        session.close()
    }

    @Test
    fun braveSearchHistoryViewModelDerivesEntriesAcrossLoadedAndUnloadedChatsModelsDeletionsAndExpiry() = runTest {
        val secondToolModel = ModelCatalog.QWEN35_0_8B.copy(
            id = "qwen-second",
            displayName = "Qwen Second",
            supportsTools = true,
        )
        val app = SessionFixture(temp.root, testScheduler).apply {
            models = listOf(ModelCatalog.QWEN35_0_8B, secondToolModel, ModelCatalog.PEACEBELL_V1_291M)
            braveSearchTransport = BraveSearchTransport { request ->
                when (request.query) {
                    "failing network query" -> throw java.io.IOException("Brave Search HTTP 503")
                    "empty results query" -> """{"web":{"results":[]}}"""
                    else -> """
                        {"web":{"results":[
                          {"title":"Hit 1","url":"https://example.org/1","description":"First"},
                          {"title":"Hit 2","url":"https://example.org/2","description":"Second"}
                        ]}}
                    """.trimIndent()
                }
            }
        }
        Dispatchers.setMain(app.dispatcher)
        try {
            // Session 1: run an early search in chat A (at t = 1_000_000L), then start chat B so
            // chat A becomes an unloaded encrypted session on disk at the next unlock!
            app.clock.now = 1_000_000L
            var session = app.open()
            runCurrent()
            assertTrue(session.braveApiKeyStore.save("BSA_history_key".toCharArray()))
            val settingsVm1 = viewModelOver(session)
            settingsVm1.onBraveSearchChange(qwen, true)
            settingsVm1.onBraveSearchChange(secondToolModel.id, true)
            settingsVm1.onBraveAlwaysAllowChange(true)

            val chatAId = session.openSession.id
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=brave_search>\n<parameter=query>\nolder unloaded query\n</parameter>\n</function>\n</tool_call>"),
            )
            app.engine.enqueueReply(listOf("Answered in chat A."))
            session.chat.send(chatAId, "First chat question")
            runCurrent()

            // Advance 2 hours (t = 1_000_000 + 2h) and run two searches in chat B across a mid-chat model switch.
            app.clock.advance(2 * MessageLifetime.HOUR_MILLIS)
            session.chat.newChat()
            runCurrent()
            val chatBId = session.openSession.id

            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=brave_search>\n<parameter=query>\nchat b qwen query\n</parameter>\n</function>\n</tool_call>"),
            )
            app.engine.enqueueReply(listOf("First reply in chat B."))
            session.chat.send(chatBId, "Second chat question")
            runCurrent()

            app.clock.advance(10_000L)
            session.chat.selectModel(chatBId, secondToolModel.id)
            runCurrent()
            app.engine.enqueueReply(
                listOf(
                    "<tool_call>\n<function=brave_search>\n<parameter=query>\nempty results query\n</parameter>\n</function>\n</tool_call>\n" +
                        "<tool_call>\n<function=brave_search>\n<parameter=query>\nfailing network query\n</parameter>\n</function>\n</tool_call>",
                ),
            )
            app.engine.enqueueReply(listOf("Second reply in chat B."))
            session.chat.send(chatBId, "Follow up with second model")
            runCurrent()

            // Lock and verify zero separate search-history file or cleartext query exists on disk.
            session.close()
            assertTrue("no separate history store exists on disk", app.fileNames().none { "history" in it })
            assertFalse(app.diskContains("older unloaded query"))
            assertFalse(app.diskContains("chat b qwen query"))

            // Session 2: chat B was active last so chat A stays unloaded on disk (`!chat.isLoaded(chatAId)`).
            session = app.open()
            runCurrent()
            assertFalse("chat A starts unloaded on disk", session.chat.isLoaded(chatAId))
            assertTrue("chat B is open in memory", session.chat.isLoaded(chatBId))

            // Turn off Always allow and decline a query in chat C -> declined search MUST NOT enter history!
            val settingsVm2 = viewModelOver(session)
            settingsVm2.onBraveAlwaysAllowChange(false)
            session.chat.newChat()
            runCurrent()
            val chatCId = session.openSession.id
            app.clock.advance(5_000L)
            app.engine.enqueueReply(
                listOf("<tool_call>\n<function=brave_search>\n<parameter=query>\ndeclined secret query\n</parameter>\n</function>\n</tool_call>"),
            )
            app.engine.enqueueReply(listOf("Skipped declined query."))
            session.chat.send(chatCId, "Third chat with declined search")
            runCurrent()
            session.chat.decideBraveSearch(us.theworkmans.proseplow.core.brave.BraveSearchDecision.DENY)
            runCurrent()

            val historyVm = BraveSearchHistoryViewModel(
                chat = session.chat,
                settings = session.settings,
                clock = session.sessionClock,
                formatTimestamp = { millis -> "ts:$millis" },
                ioDispatcher = app.dispatcher,
            )
            runCurrent()

            assertFalse(historyVm.state.value.loading)
            val items = historyVm.state.value.items
            assertEquals(
                listOf(
                    "failing network query",
                    "empty results query",
                    "chat b qwen query",
                    "older unloaded query",
                ),
                items.map { it.query },
            )
            assertEquals(
                listOf(secondToolModel.id, secondToolModel.id, qwen, qwen),
                items.map { it.modelId },
            )
            assertTrue(items[0].failed)
            assertNull(items[0].resultCount)
            assertFalse(items[1].failed)
            assertEquals(0, items[1].resultCount)
            assertEquals(2, items[2].resultCount)
            assertEquals(2, items[3].resultCount)
            assertEquals("First chat question", items[3].chatTitle)
            assertEquals("ts:${items[3].timestampMillis}", items[3].formattedTime)

            // Shortening "Delete chats after" to 1 hour expires unloaded chat A (2+ hours old) while chat B survives!
            session.changeMessageLifetime(MessageLifetime.ONE_HOUR)
            runCurrent()
            assertEquals(
                listOf("failing network query", "empty results query", "chat b qwen query"),
                historyVm.state.value.items.map { it.query },
            )

            // Deleting chat B removes all remaining entries immediately!
            session.chat.deleteChat(chatBId)
            runCurrent()
            assertTrue(historyVm.state.value.items.isEmpty())
            session.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun braveSearchHistoryNormalisesUnloadedFileDatedAndPartialSessionsAndAbortsOnKeyDestruction() = runTest {
        val app = SessionFixture(temp.root, testScheduler)
        Dispatchers.setMain(app.dispatcher)
        try {
            app.clock.now = 6_000_000L
            // 1. Plant an unloaded legacy file-dated session (createdAtMillis = 0, updatedAtMillis = 0,
            // undated message timestamps = 0) whose on-disk .enc mtime is 5_000_000L (1,000 s ago).
            val legacyFileTime = 5_000_000L
            val legacySession = ChatSession(
                id = "legacy-file-dated",
                title = "Legacy File Chat",
                createdAtMillis = 0L,
                updatedAtMillis = 0L,
                modelId = qwen,
                messages = listOf(
                    ChatMessage(id = "lu1", role = Role.USER, text = "Old question", createdAtMillis = 0L),
                    ChatMessage(
                        id = "lt1",
                        role = Role.TOOL,
                        text = "results",
                        createdAtMillis = 0L,
                        toolName = "brave_search",
                        toolSummary = "Searched Brave: legacy file dated query (1)",
                        toolFailed = false,
                    ),
                ),
            )
            app.plant(legacySession)
            assertTrue(File(app.layout.sessions, "${legacySession.id}.enc").setLastModified(legacyFileTime))

            // 2. Plant an unloaded partially-readable session (schemaVersion 2 -> incomplete != null)
            // whose first message (1_000_000L) is older than 1 hour at t = 6_000_000L, while its
            // on-disk file mtime (5_500_000L) is only 500 s old.
            val partialFileTime = 5_500_000L
            val partialSession = ChatSession(
                id = "partial-newer-schema",
                title = "Newer Schema Chat",
                createdAtMillis = 1_000_000L,
                updatedAtMillis = 1_000_000L,
                modelId = qwen,
                messages = listOf(
                    ChatMessage(id = "pu1", role = Role.USER, text = "Question", createdAtMillis = 1_000_000L),
                    ChatMessage(
                        id = "pt1",
                        role = Role.TOOL,
                        text = "results",
                        createdAtMillis = 1_005_000L,
                        toolName = "brave_search",
                        toolSummary = "Searched Brave: partial schema query (4)",
                        toolFailed = false,
                    ),
                ),
            )
            app.plant(partialSession) { json -> json.replace("\"schemaVersion\":1", "\"schemaVersion\":2") }

            // Create an active foreground chat so both planted sessions stay unloaded on disk.
            val session = app.open()
            runCurrent()
            assertTrue(File(app.layout.sessions, "${partialSession.id}.enc").setLastModified(partialFileTime))
            app.engine.enqueueReply(listOf("Active chat reply."))
            session.chat.send(session.openSession.id, "Keep foreground chat active")
            runCurrent()
            assertFalse(session.chat.isLoaded(legacySession.id))
            assertFalse(session.chat.isLoaded(partialSession.id))

            val historyVm = BraveSearchHistoryViewModel(
                chat = session.chat,
                settings = session.settings,
                clock = session.sessionClock,
                formatTimestamp = { millis -> "ts:$millis" },
                ioDispatcher = app.dispatcher,
            )
            runCurrent()

            val initialItems = historyVm.state.value.items
            assertEquals(
                listOf("legacy file dated query", "partial schema query"),
                initialItems.map { it.query },
            )
            assertEquals("undated message takes on-disk file mtime, not 0L", legacyFileTime, initialItems[0].timestampMillis)
            assertEquals(1_005_000L, initialItems[1].timestampMillis)

            // Under a 1-hour lifetime at t = 6_000_000L:
            // - legacySession (file mtime 5_000_000L, age 1,000 s < 3,600 s) survives;
            // - partialSession (incomplete = true, file mtime 5_500_000L, age 500 s < 3,600 s) also survives!
            session.changeMessageLifetime(MessageLifetime.ONE_HOUR)
            runCurrent()
            assertEquals(
                listOf("legacy file dated query", "partial schema query"),
                historyVm.state.value.items.map { it.query },
            )

            // Advance 2 hours so both file mtimes are now > 1 hour old -> refresh() drops both!
            app.clock.advance(2 * MessageLifetime.HOUR_MILLIS)
            historyVm.refresh()
            runCurrent()
            assertTrue(historyVm.state.value.items.isEmpty())
            session.close()

            // 3. Verify KeyDestroyedException propagates from readSessionForHistory and aborts
            // BraveSearchHistoryViewModel's unloaded scan cleanly without crashing.
            val ephemeralCipher = TestKeys.cipher()
            val kSession = ChatSession(
                id = "destroyed-key-chat",
                title = "Locked Mid-Scan",
                createdAtMillis = app.clock.now,
                updatedAtMillis = app.clock.now,
                modelId = qwen,
                messages = listOf(
                    ChatMessage(id = "ku1", role = Role.USER, text = "Hi", createdAtMillis = app.clock.now),
                    ChatMessage(
                        id = "kt1",
                        role = Role.TOOL,
                        text = "hits",
                        createdAtMillis = app.clock.now,
                        toolName = "brave_search",
                        toolSummary = "Searched Brave: key destroyed query (1)",
                        toolFailed = false,
                    ),
                ),
            )
            app.layout.sessions.mkdirs()
            File(app.layout.sessions, "${kSession.id}.enc").writeBytes(
                ephemeralCipher.seal(
                    us.theworkmans.proseplow.DataLayout.sessionPurpose(kSession.id),
                    us.theworkmans.proseplow.core.chat.SessionCodec.encode(kSession).toByteArray(),
                ),
            )
            // Remove index/chats from previous cipher so open(ephemeralCipher) adopts kSession cleanly,
            // plus a second newer chat so kSession starts unloaded on disk.
            app.layout.sessionIndex.delete()
            File(app.layout.sessions, "${legacySession.id}.enc").delete()
            File(app.layout.sessions, "${partialSession.id}.enc").delete()
            app.layout.sessions.listFiles()?.filter { it.name != "${kSession.id}.enc" }?.forEach { it.delete() }
            app.layout.settings.delete()

            val sessionWithKey = app.open(cipher = ephemeralCipher)
            runCurrent()
            sessionWithKey.chat.newChat()
            app.engine.enqueueReply(listOf("New chat active."))
            sessionWithKey.chat.send(sessionWithKey.openSession.id, "Foreground message")
            runCurrent()
            sessionWithKey.close()

            val reopened = app.open(cipher = ephemeralCipher)
            runCurrent()
            assertFalse("kSession must start unloaded on disk", reopened.chat.isLoaded(kSession.id))

            // Start BraveSearchHistoryViewModel (queues ioDispatcher scan), then destroy the key before scan runs!
            val abortedHistoryVm = BraveSearchHistoryViewModel(
                chat = reopened.chat,
                settings = reopened.settings,
                clock = reopened.sessionClock,
                formatTimestamp = { "ts:$it" },
                ioDispatcher = app.dispatcher,
            )
            ephemeralCipher.destroy()
            assertThrows(KeyDestroyedException::class.java) {
                reopened.chat.readSessionForHistory(kSession.id)
            }
            runCurrent()
            assertFalse(abortedHistoryVm.state.value.loading)
            assertTrue(abortedHistoryVm.state.value.items.isEmpty())
            reopened.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun togglingAllowWhileLockedAndMutatingBraveApiKeyLiveRestagesArmedTimersAndSchedulesWhileUnlocked() = runTest {
        val vault = SoftwareKeyVault()
        val app = SessionFixture(temp.root, testScheduler)
        val scheduleIndex = ArmedScheduleStore(app.layout.armedJobs)
        val staging = ArmedJobStagingStore(app.layout.armedJobs, vault, scheduleIndex)
        Dispatchers.setMain(app.dispatcher)
        try {
            val session = AppSession(
                cipher = app.cipher,
                layout = app.layout,
                engine = app.engine,
                models = app.models,
                mainDispatcher = app.dispatcher,
                ioDispatcher = app.dispatcher,
                clock = app.clock,
                ids = SequentialIds("u1-"),
                keyVault = vault,
                armedScheduleStore = scheduleIndex,
                armedJobStagingStore = staging,
            )
            runCurrent()

            val vm = viewModelOver(session)
            val keyVm = BraveSearchSettingsViewModel(
                keyStore = session.braveApiKeyStore,
                transport = session.braveSearchTransport,
                ioDispatcher = app.dispatcher,
            )

            // Enable per-model switches for Wikipedia, Brave Search, and Web fetch on Qwen;
            // all three "Allow while locked" toggles start OFF by default.
            vm.enableWikipediaWithoutEmail(qwen)
            vm.onBraveSearchChange(qwen, true)
            vm.onWebFetchChange(qwen, true)
            vm.addWebFetchAllowedDomain("docs.example.com")
            keyVm.saveApiKey("BSA_initial_token".toCharArray())
            runCurrent()

            assertFalse(vm.stored.value.wikipediaAllowWhileLocked)
            assertFalse(vm.stored.value.braveSearch.allowWhileLocked)
            assertFalse(vm.stored.value.webFetch.allowWhileLocked)

            // Arm both a countdown timer and an enabled recurring schedule while unlocked.
            val timer = (session.timerStore.createFromUi(
                label = "LiveTimer",
                durationSeconds = 300L,
                prompt = "Check updates",
                modelId = qwen,
                targetChatId = null,
                contextMode = LockedContextMode.STANDALONE,
            ) as TimerStore.CreateResult.Created).record
            val schedule = (session.scheduleStore.createFromUi(
                label = "LiveSchedule",
                cadence = ScheduleCadence.Daily(9, 0),
                prompt = "Daily briefing",
                modelId = qwen,
                targetChatId = null,
                contextMode = LockedContextMode.STANDALONE,
            ) as ScheduleStore.SaveResult.Saved).record
            runCurrent()

            // Initially, neither staged bundle carries any locked network tool permissions or API key bytes!
            for (jobId in listOf(timer.id, schedule.id)) {
                val initial = staging.peekArmedBundle(jobId)!!
                assertFalse(initial.wikipediaEnabled)
                assertNull(initial.wikipediaEndpointUrl)
                assertFalse(initial.braveSearchEnabled)
                assertNull(initial.braveApiKeyBytes)
                assertFalse(initial.webFetchEnabled)
                assertTrue(initial.webFetchPreferences.allowedDomains.isEmpty())
                initial.wipeSecrets()
            }

            // Toggle "Allow while locked" ON for all three network tools while still unlocked ->
            // AppSession live-restages both files/armed-jobs/<id>.enc bundles immediately!
            vm.onWikipediaAllowWhileLockedChange(true)
            vm.onBraveAllowWhileLockedChange(true)
            vm.onWebFetchAllowWhileLockedChange(true)
            runCurrent()

            assertTrue(vm.stored.value.wikipediaAllowWhileLocked)
            assertTrue(vm.stored.value.braveSearch.allowWhileLocked)
            assertTrue(vm.stored.value.webFetch.allowWhileLocked)

            for (jobId in listOf(timer.id, schedule.id)) {
                val enabled = staging.peekArmedBundle(jobId)!!
                assertTrue(enabled.wikipediaEnabled)
                assertEquals("https://en.wikipedia.org", enabled.wikipediaEndpointUrl)
                assertTrue(enabled.braveSearchEnabled)
                assertNotNull(enabled.braveApiKeyBytes)
                assertEquals("BSA_initial_token", String(enabled.braveApiKeyBytes!!, Charsets.UTF_8))
                assertTrue(enabled.webFetchEnabled)
                assertEquals(listOf("docs.example.com"), enabled.webFetchPreferences.allowedDomains)
                enabled.wipeSecrets()
            }

            // Replace the saved Brave API key with a brand-new key (hasKey stays true -> mutationVersion increments!) ->
            // both armed bundles immediately update on disk with the new key!
            keyVm.saveApiKey("BSA_rotated_token_2".toCharArray())
            runCurrent()
            for (jobId in listOf(timer.id, schedule.id)) {
                val rotated = staging.peekArmedBundle(jobId)!!
                assertTrue(rotated.braveSearchEnabled)
                assertEquals("BSA_rotated_token_2", String(rotated.braveApiKeyBytes!!, Charsets.UTF_8))
                rotated.wipeSecrets()
            }

            // Clear the Brave API key while unlocked -> staged API key is purged from disk IMMEDIATELY even before lock!
            keyVm.clearApiKey()
            runCurrent()
            for (jobId in listOf(timer.id, schedule.id)) {
                val cleared = staging.peekArmedBundle(jobId)!!
                assertFalse("clearing API key must disable locked Brave Search immediately", cleared.braveSearchEnabled)
                assertNull("clearing API key must purge staged API key bytes from disk immediately", cleared.braveApiKeyBytes)
                assertTrue("Wikipedia stays staged", cleared.wikipediaEnabled)
                assertTrue("Web fetch stays staged", cleared.webFetchEnabled)
                cleared.wipeSecrets()
            }

            // Save a key again, then toggle "Allow while locked" OFF for all three network tools ->
            // all staged network flags, endpoints, allowed domains and key bytes are purged on disk immediately!
            keyVm.saveApiKey("BSA_token_3".toCharArray())
            runCurrent()
            staging.peekArmedBundle(timer.id)!!.let { restaged ->
                assertEquals("BSA_token_3", String(restaged.braveApiKeyBytes!!, Charsets.UTF_8))
                restaged.wipeSecrets()
            }

            vm.onWikipediaAllowWhileLockedChange(false)
            vm.onBraveAllowWhileLockedChange(false)
            vm.onWebFetchAllowWhileLockedChange(false)
            runCurrent()

            for (jobId in listOf(timer.id, schedule.id)) {
                val disabled = staging.peekArmedBundle(jobId)!!
                assertFalse(disabled.wikipediaEnabled)
                assertNull(disabled.wikipediaEndpointUrl)
                assertFalse(disabled.braveSearchEnabled)
                assertNull(disabled.braveApiKeyBytes)
                assertFalse(disabled.webFetchEnabled)
                assertTrue(disabled.webFetchPreferences.allowedDomains.isEmpty())
                disabled.wipeSecrets()
            }

            session.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun leaseTransitionsRefreshStagedBundlesFilterWebFetchCertsAndDestroyedDataKeyPreservesUnloadedBundles() = runTest {
        val vault = SoftwareKeyVault()
        val app = SessionFixture(temp.root, testScheduler)
        val scheduleIndex = ArmedScheduleStore(app.layout.armedJobs)
        val staging = ArmedJobStagingStore(app.layout.armedJobs, vault, scheduleIndex)
        Dispatchers.setMain(app.dispatcher)
        try {
            // Session 1: create an unloaded target chat with history on disk, then switch active chat
            // to a second conversation so the first chat stays unloaded when Session 2 opens.
            val session1 = app.open()
            runCurrent()
            val unloadedChatId = session1.openSession.id
            app.engine.enqueueReply(listOf("Reply in unloaded chat."))
            session1.chat.send(unloadedChatId, "Important unloaded turn")
            runCurrent()

            session1.chat.newChat()
            runCurrent()
            val activeChatId = session1.openSession.id
            app.engine.enqueueReply(listOf("Reply in active chat."))
            session1.chat.send(activeChatId, "Active chat turn")
            runCurrent()
            session1.close()

            var keyDestroyed = false
            val switchableCipher = object : DataCipher by app.cipher {
                override fun seal(purpose: String, plaintext: ByteArray): ByteArray {
                    if (keyDestroyed) throw KeyDestroyedException()
                    return app.cipher.seal(purpose, plaintext)
                }

                override fun open(purpose: String, blob: ByteArray): ByteArray {
                    if (keyDestroyed) throw KeyDestroyedException()
                    return app.cipher.open(purpose, blob)
                }
            }

            // Session 2: activeChatId is open in memory; unloadedChatId remains unloaded on disk.
            val session2 = AppSession(
                cipher = switchableCipher,
                layout = app.layout,
                engine = app.engine,
                models = app.models,
                mainDispatcher = app.dispatcher,
                ioDispatcher = app.dispatcher,
                clock = app.clock,
                ids = SequentialIds("u2-"),
                keyVault = vault,
                armedScheduleStore = scheduleIndex,
                armedJobStagingStore = staging,
            )
            runCurrent()
            assertEquals(activeChatId, session2.openSession.id)

            val vm = viewModelOver(session2)
            val keyVm = BraveSearchSettingsViewModel(
                keyStore = session2.braveApiKeyStore,
                transport = session2.braveSearchTransport,
                ioDispatcher = app.dispatcher,
            )

            vm.enableWikipediaWithoutEmail(qwen)
            vm.onBraveSearchChange(qwen, true)
            vm.onWebFetchChange(qwen, true)
            vm.addWebFetchAllowedDomain("example.com")
            vm.addWebFetchAllowedDomain("192.168.1.50")
            vm.onWikipediaAllowWhileLockedChange(true)
            vm.onBraveAllowWhileLockedChange(true)
            vm.onWebFetchAllowWhileLockedChange(true)
            keyVm.saveApiKey("BSA_lease_and_key_test".toCharArray())
            runCurrent()

            fun fakeCert(host: String, port: Int, tag: Byte): TrustedCertificate {
                val der = byteArrayOf(0x30, 0x03, 0x02, 0x01, tag)
                val fp = "%02X".format(tag)
                return TrustedCertificate(
                    host = host,
                    port = port,
                    trustedAtMillis = 1_000L,
                    derBase64 = Base64.getEncoder().encodeToString(der),
                    details = CertificateDetails(
                        subject = "CN=$host",
                        issuer = "CN=$host",
                        isSelfSigned = true,
                        subjectAlternativeNames = listOf(host),
                        notBeforeMillis = 0L,
                        notAfterMillis = 2_000_000_000_000L,
                        notBeforeUtc = "1970-01-01 00:00 UTC",
                        notAfterUtc = "2033-05-18 03:33 UTC",
                        publicKeyAlgorithm = "RSA",
                        publicKeyBits = 2048,
                        serialNumberHex = fp,
                        sha256Fingerprint = fp,
                    ),
                )
            }

            // Pin an allowed subdomain cert, an unlisted domain cert, and a private-LAN IP cert.
            session2.trustedCertificateStore.trust(fakeCert("docs.example.com", 8443, 1))
            session2.trustedCertificateStore.trust(fakeCert("unlisted.example.org", 8443, 2))
            session2.trustedCertificateStore.trust(fakeCert("192.168.1.50", 8443, 3))
            runCurrent()

            val timer = (session2.timerStore.createFromUi(
                label = "UnloadedCtxTimer",
                durationSeconds = 600L,
                prompt = "Timer check",
                modelId = qwen,
                targetChatId = unloadedChatId,
                contextMode = LockedContextMode.RECENT_CONTEXT,
            ) as TimerStore.CreateResult.Created).record
            val schedule = (session2.scheduleStore.createFromUi(
                label = "UnloadedCtxSchedule",
                cadence = ScheduleCadence.Daily(10, 0),
                prompt = "Schedule check",
                modelId = qwen,
                targetChatId = unloadedChatId,
                contextMode = LockedContextMode.RECENT_CONTEXT,
            ) as ScheduleStore.SaveResult.Saved).record
            runCurrent()

            // Finding 4: only policy-permitted Web fetch certificates are staged while blockPrivateAddresses = true!
            for (jobId in listOf(timer.id, schedule.id)) {
                val staged = staging.peekArmedBundle(jobId)!!
                assertTrue(staged.stagedHistory.any { it.content.contains("Important unloaded turn") })
                assertEquals("BSA_lease_and_key_test", String(staged.braveApiKeyBytes!!, Charsets.UTF_8))
                assertEquals(
                    "unlisted and blocked-private-LAN certs must not be staged into webFetchPinnedCerts",
                    listOf("docs.example.com"),
                    staged.webFetchPinnedCerts.map { it.host },
                )
                staged.wipeSecrets()
            }

            // Turning blockPrivateAddresses OFF allows the explicitly allow-listed private LAN cert while still excluding unlisted.example.org!
            vm.onWebFetchBlockPrivateChange(false)
            runCurrent()
            staging.peekArmedBundle(timer.id)!!.let { staged ->
                assertEquals(
                    setOf("docs.example.com", "192.168.1.50"),
                    staged.webFetchPinnedCerts.map { it.host }.toSet(),
                )
                staged.wipeSecrets()
            }
            vm.onWebFetchBlockPrivateChange(true)
            runCurrent()

            // Finding 3: revoking "Allow while locked" right before finishOnly() -> resume() still refreshes armed-jobs/*.enc!
            vm.onBraveAllowWhileLockedChange(false)
            session2.finishOnly()
            runCurrent()
            session2.resume()
            runCurrent()

            for (jobId in listOf(timer.id, schedule.id)) {
                val afterLeaseRevoke = staging.peekArmedBundle(jobId)!!
                assertFalse("revocation before finishOnly/resume must purge braveSearchEnabled", afterLeaseRevoke.braveSearchEnabled)
                assertNull("revocation before finishOnly/resume must purge staged API key bytes", afterLeaseRevoke.braveApiKeyBytes)
                assertTrue(afterLeaseRevoke.stagedHistory.any { it.content.contains("Important unloaded turn") })
                afterLeaseRevoke.wipeSecrets()
            }

            // Re-enable Brave "Allow while locked" while in finishOnly() (DataKey still live during lease) -> stages cleanly!
            session2.finishOnly()
            vm.onBraveAllowWhileLockedChange(true)
            runCurrent()
            session2.resume()
            runCurrent()

            for (jobId in listOf(timer.id, schedule.id)) {
                val reEnabled = staging.peekArmedBundle(jobId)!!
                assertTrue(reEnabled.braveSearchEnabled)
                assertEquals("BSA_lease_and_key_test", String(reEnabled.braveApiKeyBytes!!, Charsets.UTF_8))
                assertTrue(reEnabled.stagedHistory.any { it.content.contains("Important unloaded turn") })
                reEnabled.wipeSecrets()
            }

            // Finding 1: if DataKey is destroyed before a late refreshAllStagedBundles() runs, unloaded stagedHistory
            // and braveApiKeyBytes on disk MUST remain intact (never overwritten with degraded empty bundles), and
            // KeyDestroyedException must not escape to writeFailure!
            keyDestroyed = true
            session2.timerStore.refreshAllStagedBundles()
            session2.scheduleStore.refreshAllStagedBundles()
            assertNull(session2.writeFailure.value)

            for (jobId in listOf(timer.id, schedule.id)) {
                val preserved = staging.peekArmedBundle(jobId)!!
                assertTrue(
                    "destroyed DataKey must not strip unloaded stagedHistory from armed-jobs/$jobId.enc",
                    preserved.stagedHistory.any { it.content.contains("Important unloaded turn") },
                )
                assertTrue(
                    "destroyed DataKey must not disable staged Brave Search in armed-jobs/$jobId.enc",
                    preserved.braveSearchEnabled,
                )
                assertEquals(
                    "destroyed DataKey must not strip staged Brave API key bytes from armed-jobs/$jobId.enc",
                    "BSA_lease_and_key_test",
                    String(preserved.braveApiKeyBytes!!, Charsets.UTF_8),
                )
                preserved.wipeSecrets()
            }

            // Creating a timer or schedule after DataKey destruction fails closed with Rejected rather than throwing or staging a degraded bundle.
            assertTrue(
                session2.timerStore.createFromUi("LateTimer", 60L, "Prompt", qwen, unloadedChatId, LockedContextMode.RECENT_CONTEXT)
                    is TimerStore.CreateResult.Rejected,
            )
            assertTrue(
                session2.scheduleStore.createFromUi("LateSched", ScheduleCadence.Daily(11, 0), "Prompt", qwen, unloadedChatId, LockedContextMode.RECENT_CONTEXT)
                    is ScheduleStore.SaveResult.Rejected,
            )

            keyDestroyed = false
            session2.trustedCertificateStore.removeAll()
            runCurrent()
            session2.close()
        } finally {
            Dispatchers.resetMain()
        }
    }
}
