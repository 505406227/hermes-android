package app.hermes.android

import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpdateJournalTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun exportedLogRetainsFailuresWithoutArbitraryTextEvenAfterRestart() {
        val file = folder.newFile()
        val secret = "secret-Bearer-123"
        val release = ClientRelease(requireNotNull(StableBuild.from("v1.0.4-42")), 203L, "a".repeat(64), secret)
        val journal = UpdateJournal(file, 41)
        journal.record(UpdateStep.AutomaticDownload, release, UpdateFailure(UpdateIssue.Http, 503), 10L, 34L)
        journal.record(UpdateStep.ManualCheck, release, IOException("https://$secret.example/?token=$secret"))
        journal.record(UpdateStep.Recheck, release, UpdateFailure(UpdateIssue.Digest, digest = secret))
        repeat(45) { journal.record(UpdateStep.AutomaticCheck, release) }
        assertFalse(file.readText().contains(secret))
        file.appendText("\n$secret")
        val report = UpdateJournal(file, 42).report()
        assertEquals(35, report.lines().size)
        assertTrue(report.contains("41 → 42"))
        assertTrue(report.contains("HTTP=503  起点=10  保留字节=34  总字节=203"))
        assertTrue(report.contains("SHA-256 不一致"))
        assertFalse(report.contains(secret))
        assertFalse(report.contains("http"))
    }

    @Test fun failuresAreBoundedAndClassifiedWithoutMessages() {
        val journal = UpdateJournal(folder.newFile(), 41)
        repeat(35) { journal.record(UpdateStep.ManualDownload, failure = IOException("secret")) }
        journal.record(UpdateStep.ManualCheck, failure = UnknownHostException("secret"))
        journal.record(UpdateStep.ManualCheck, failure = SSLException("secret"))
        journal.record(UpdateStep.ManualDownload, failure = SocketTimeoutException("secret"))
        val log = journal.report()
        assertEquals(32, log.lines().size)
        assertTrue(log.contains("[Dns]") && log.contains("[Tls]") && log.contains("[Timeout]"))
        assertFalse(log.contains("secret"))
    }
}
