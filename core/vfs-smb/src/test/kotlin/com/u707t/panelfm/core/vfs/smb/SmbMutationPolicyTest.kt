package com.u707t.panelfm.core.vfs.smb

import com.hierynomus.msdtyp.AccessMask
import org.junit.Assert.*
import org.junit.Test

class SmbMutationPolicyTest {
    @Test fun renameRequiresDeleteAccess() {
        assertTrue(smbAccess(true, true).contains(AccessMask.DELETE))
        assertFalse(smbAccess(true, false).contains(AccessMask.DELETE))
    }
    @Test fun recursiveNamesStayInTheCurrentDirectory() {
        listOf(".", "..", "../x", "a/b", "a\\b", "").forEach { assertFalse(isSmbChildName(it)) }
        assertTrue(isSmbChildName("正常.txt"))
    }
}
