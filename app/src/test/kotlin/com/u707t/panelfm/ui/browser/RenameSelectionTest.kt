package com.u707t.panelfm.ui.browser

import org.junit.Assert.assertEquals
import org.junit.Test

class RenameSelectionTest {
    private fun replaceSelection(name: String, replacement: String, directory: Boolean = false): String =
        replacement + name.substring(renameSelectionEnd(name, directory))

    @Test fun `typing a new basename keeps the file extension`() {
        assertEquals("假期.jpg", replaceSelection("IMG_20261207.jpg", "假期"))
        assertEquals("说明.md", replaceSelection("README.md", "说明"))
        assertEquals("更新.txt", replaceSelection("记录.最终.txt", "更新"))
    }

    @Test fun `dots in folder names do not preserve a false extension`() {
        assertEquals("归档", replaceSelection("release.2.8", "归档", directory = true))
    }

    @Test fun `dotfiles and extensionless names are fully replaced`() {
        assertEquals(".env", replaceSelection(".gitignore", ".env"))
        assertEquals("LICENSE", replaceSelection("README", "LICENSE"))
        assertEquals("notes", replaceSelection("notes.", "notes"))
    }

    @Test fun `empty and single dot inputs have valid selection bounds`() {
        assertEquals(0, renameSelectionEnd("", false))
        assertEquals(1, renameSelectionEnd(".", false))
    }
}
