package jp.nuits.echomuse.device

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class CommandScopeTest {
    @Test
    fun noticesOwnerChangeWhileRunning() {
        var ownerValid = true
        val scope = CommandScope { ownerValid }
        scope.ensureValid()
        ownerValid = false
        assertFalse(scope.isValid())
        assertThrows(OwnerChangedException::class.java) { scope.ensureValid() }
    }
}
