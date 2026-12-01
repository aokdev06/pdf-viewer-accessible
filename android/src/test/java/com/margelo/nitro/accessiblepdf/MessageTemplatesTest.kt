package com.margelo.nitro.accessiblepdf

import org.junit.Assert.assertEquals
import org.junit.Test

class MessageTemplatesTest {
  @Test
  fun formatTemplate_replacesPlaceholders() {
    val out =
      formatTemplate(
        "Page {page} of {pageCount}",
        mapOf("page" to "3", "pageCount" to "12"),
      )
    assertEquals("Page 3 of 12", out)
  }

  @Test
  fun formatTemplate_leavesUnknownKeys() {
    assertEquals("Hello {name}", formatTemplate("Hello {name}", emptyMap()))
  }

  @Test
  fun defaultEnMessages_matchEnglishCopy() {
    val messages = defaultEnMessages()
    assertEquals("Document loading", messages.loadingPdf)
    assertEquals("{title}. This PDF is not accessible.", messages.notAccessibleLabel)
  }
}
