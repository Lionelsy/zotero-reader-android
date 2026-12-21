package io.github.lionelsy.zoteroreader.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ListSelectionControllerTest {

    @Test
    fun enteringWithAnItemSelectsItAndNormalTapTogglesInSelectionMode() {
        val controller = ListSelectionController()
        assertFalse(controller.selectionMode.value)
        controller.toggle("A")
        assertTrue("toggling outside selection mode is ignored", controller.selectedItemKeys.value.isEmpty())

        controller.enterSelection("A")
        assertTrue(controller.selectionMode.value)
        assertEquals(setOf("A"), controller.selectedItemKeys.value)
        controller.toggle("B")
        assertEquals(setOf("A", "B"), controller.selectedItemKeys.value)
        controller.toggle("A")
        assertEquals(setOf("B"), controller.selectedItemKeys.value)
    }

    @Test
    fun enteringWithoutItemStartsEmptyAndBlankKeysAreIgnored() {
        val controller = ListSelectionController()
        controller.enterSelection()
        assertTrue(controller.selectionMode.value)
        assertTrue(controller.selectedItemKeys.value.isEmpty())
        controller.toggle("")
        controller.toggle(" ")
        assertEquals(emptySet<String>(), controller.selectedItemKeys.value)
    }

    @Test
    fun toggleAllVisibleSelectsThenDeselectsOnlyVisibleRows() {
        val controller = ListSelectionController()
        controller.enterSelection("A")
        controller.toggleAllVisible(listOf("B", "C"))
        assertEquals(setOf("A", "B", "C"), controller.selectedItemKeys.value)

        controller.toggleAllVisible(listOf("A", "B", "C"))
        assertEquals(emptySet<String>(), controller.selectedItemKeys.value)

        controller.toggleAllVisible(listOf("A", "A", "", "B"))
        assertEquals(setOf("A", "B"), controller.selectedItemKeys.value)
        controller.toggleAllVisible(listOf("A", "B"))
        assertTrue(controller.selectedItemKeys.value.isEmpty())
        controller.toggleAllVisible(emptyList())
        assertTrue("empty visible list is a no-op", controller.selectedItemKeys.value.isEmpty())
    }

    @Test
    fun selectAllReplacesSelectionAndIsIgnoredOutsideSelectionMode() {
        val controller = ListSelectionController()
        controller.selectAll(listOf("A", "B"))
        assertTrue(controller.selectedItemKeys.value.isEmpty())
        controller.enterSelection("A")
        controller.selectAll(listOf("B", "", "C", "B"))
        assertEquals(setOf("B", "C"), controller.selectedItemKeys.value)
    }

    @Test
    fun exitClearAndResetLeaveSelectionModeAndDropSelectedKeys() {
        listOf<Pair<String, (ListSelectionController) -> Unit>>(
            "exit" to { it.exit() },
            "clear" to { it.clear() },
            "reset" to { it.reset() }
        ).forEach { (name, action) ->
            val controller = ListSelectionController()
            controller.enterSelection("A")
            controller.toggle("B")
            action(controller)
            assertFalse("$name must leave selection mode", controller.selectionMode.value)
            assertTrue("$name must clear selection", controller.selectedItemKeys.value.isEmpty())
        }
    }
}
