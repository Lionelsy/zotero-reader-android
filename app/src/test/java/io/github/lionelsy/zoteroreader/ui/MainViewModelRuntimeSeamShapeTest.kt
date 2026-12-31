package io.github.lionelsy.zoteroreader.ui

import java.lang.reflect.Modifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Shape guard for the runtime-services seam: MainViewModel must accept the runtime services as
 * its trailing constructor parameter, and the services type must expose the frozen injection
 * fields. The check goes through reflection so the file compiles against the pre-seam baseline
 * and fails there at runtime as an assertion failure instead of a linkage error.
 */
class MainViewModelRuntimeSeamShapeTest {

    @Test
    fun mainViewModelExposesATrailingRuntimeServicesConstructorParameter() {
        val mainViewModel = runCatching {
            Class.forName(MAIN_VIEW_MODEL_TYPE)
        }.getOrNull()
        assertNotNull(
            "$MAIN_VIEW_MODEL_TYPE must be loadable on the unit-test classpath",
            mainViewModel
        )

        val trailingParameterTypes = mainViewModel!!.declaredConstructors.map { constructor ->
            constructor.parameterTypes.lastOrNull()?.name
        }
        assertTrue(
            "MainViewModel must expose a constructor whose trailing parameter is " +
                "$RUNTIME_SERVICES_TYPE, but the declared constructors end with " +
                "$trailingParameterTypes",
            trailingParameterTypes.contains(RUNTIME_SERVICES_TYPE)
        )
    }

    @Test
    fun runtimeServicesTypeDeclaresTheFrozenInjectionFields() {
        val servicesType = runCatching {
            Class.forName(RUNTIME_SERVICES_TYPE)
        }.getOrNull()
        assertNotNull("$RUNTIME_SERVICES_TYPE must exist", servicesType)

        val declaredMethods = servicesType!!.declaredMethods
        val zeroArgMethodsByName = declaredMethods
            .filter { it.parameterCount == 0 }
            .associateBy { it.name }
        for ((getterName, expectedReturnType) in EXPECTED_GETTERS) {
            val getter = zeroArgMethodsByName[getterName]
            assertNotNull(
                "MainViewModelRuntimeServices must declare $getterName; declared methods are " +
                    declaredMethods.map { it.name }.sorted(),
                getter
            )
            val resolvedGetter = getter!!
            assertTrue(
                "$getterName must be a public getter",
                Modifier.isPublic(resolvedGetter.modifiers)
            )
            assertEquals(
                "$getterName must return the frozen injection type",
                expectedReturnType,
                resolvedGetter.returnType.name
            )
        }
    }

    private companion object {
        const val MAIN_VIEW_MODEL_TYPE = "io.github.lionelsy.zoteroreader.ui.MainViewModel"
        const val RUNTIME_SERVICES_TYPE =
            "io.github.lionelsy.zoteroreader.ui.MainViewModelRuntimeServices"

        val EXPECTED_GETTERS: Map<String, String> = linkedMapOf(
            "getTransferCoordinator" to
                "io.github.lionelsy.zoteroreader.sync.transfer.PdfTransferCoordinator",
            "getMaintenanceGate" to "io.github.lionelsy.zoteroreader.sync.MaintenanceGate",
            "getClearAllData" to "io.github.lionelsy.zoteroreader.sync.ClearAllDataController",
            "getSyncController" to "io.github.lionelsy.zoteroreader.sync.SyncController",
            "getOauthCallbacks" to "io.github.lionelsy.zoteroreader.ui.OAuthCallbackHost",
            "getBeginAuxiliaryMaintenance" to "kotlin.jvm.functions.Function0",
            "getReadingProgress" to
                "io.github.lionelsy.zoteroreader.data.backup.ReadingProgressRestore"
        )
    }
}
