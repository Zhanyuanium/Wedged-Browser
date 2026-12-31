package app.doubao.wedged.webview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PageBackgroundTest {
    private val reads = mutableListOf<(String?) -> Unit>()
    private val page = PageBackground { _, callback -> reads.add(callback) }
    private val colors = mutableListOf<Int?>()

    @Test fun navigationClearsImmediatelyAndRejectsTheOldDocument() {
        page.observe { colors.add(it) }
        assertTrue(reads.isEmpty())
        page.committed()
        reads.single()("\"1:16777215\"")
        page.committed()
        page.loading()
        page.committed()
        reads.last()("2:0")
        reads[1]("1:16777215")
        page.changed("1:16777215")
        assertEquals(listOf(-1, null, 0xff000000.toInt()), colors)
    }

    @Test fun onlyTheLatestReadOfTheVisibleTabCanSetTheColor() {
        page.committed()
        assertTrue(reads.isEmpty())
        val old = page.observe { colors.add(it) }
        val current = page.observe { colors.add(it) }
        old.close()
        page.committed()
        reads.last()("1:1193046")
        reads[1]("1:0")
        reads.first()("1:16777215")
        page.committed()
        current.close()
        reads.last()("1:0")
        assertEquals(listOf(0xff123456.toInt()), colors)
    }

    @Test fun styleBurstsKeepUpdatingWhileLaterReadsArePending() {
        page.observe { colors.add(it) }
        repeat(3) { page.committed() }
        reads[0]("1:0")
        page.changed("1:16777215")
        reads[2]("1:0")
        reads[1]("1:0")
        assertEquals(listOf(0xff000000.toInt(), -1), colors)
    }

    @Test fun missingOrInvalidColorsReturnToTheme() {
        page.observe { colors.add(it) }
        for (raw in listOf(null, "1:null", "1:-1", "1:16777216")) {
            page.committed()
            reads.last()(raw)
        }
        assertEquals(listOf(null, null, null, null), colors)
    }
}
