/*******************************************************************************
 * Copyright (c) 2026 Red Hat, Inc.
 * Distributed under license by Red Hat, Inc. All rights reserved.
 * This program is made available under the terms of the
 * Eclipse Public License v2.0 which accompanies this distribution,
 * and is available at https://www.eclipse.org/legal/epl-v20.html
 *
 * Contributors:
 * Red Hat, Inc. - initial API and implementation
 ******************************************************************************/
package com.redhat.devtools.lsp4ij.features.inlineCompletion

import com.intellij.codeInsight.inline.completion.InlineCompletionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.redhat.devtools.lsp4ij.LanguageServerManager
import com.redhat.devtools.lsp4ij.LanguageServersRegistry
import com.redhat.devtools.lsp4ij.ServerStatus
import com.redhat.devtools.lsp4ij.fixtures.LSPInlineCompletionTestCase
import com.redhat.devtools.lsp4ij.fixtures.LSPInlineCompletionTestDSL
import com.redhat.devtools.lsp4ij.fixtures.testInlineCompletion
import com.redhat.devtools.lsp4ij.mock.MockLanguageServerDefinition
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities

/**
 * The platform calls [LSPInlineCompletionProvider.isEnabled] on the EDT for every keystroke, under whatever lock the
 * event came with. It must neither require a lock from the caller nor wait for anything.
 */
@RunWith(JUnit4::class)
class LSPInlineCompletionProviderThreadingTest : LSPInlineCompletionTestCase("*.pl") {

    @Test
    fun `answers inside a write action`() = withServer {
        val enabled = withContext(Dispatchers.EDT) {
            WriteCommandAction.writeCommandAction(myFixture.project).compute<Boolean, RuntimeException> {
                // The document is changed and not committed, as when typing.
                myFixture.editor.document.insertString(0, "x")
                isEnabled()
            }
        }
        assertTrue(enabled)
    }

    @Test
    fun `needs no lock from a raw Swing event`() = withServer {
        val result = CompletableDeferred<Boolean>()
        SwingUtilities.invokeLater { result.completeWith(runCatching { isEnabled() }) }
        assertTrue(withTimeout(5_000) { result.await() })
    }

    @Test
    fun `does not wait for a long background read action`() = withServer {
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val reader = ApplicationManager.getApplication().executeOnPooledThread {
            ReadAction.run<RuntimeException> {
                reading.countDown()
                release.await(20, TimeUnit.SECONDS)
            }
        }
        try {
            assertTrue(reading.await(5, TimeUnit.SECONDS))
            assertTrue(withTimeout(5_000) { withContext(Dispatchers.EDT) { isEnabled() } })
        } finally {
            release.countDown()
            reader.get(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `survives the server stopping and starting while typing`() = withServer { definition ->
        val manager = LanguageServerManager.getInstance(myFixture.project)
        coroutineScope {
            // Keystrokes go on through every state of the server.
            val typing = launch(Dispatchers.EDT) {
                while (isActive) {
                    isEnabled()
                    delay(1)
                }
            }
            repeat(3) {
                manager.stop(definition, LanguageServerManager.StopOptions().setWillDisable(false))
                awaitStatus(definition, ServerStatus.stopped)
                assertFalse(withContext(Dispatchers.EDT) { isEnabled() })
                manager.start(definition, LanguageServerManager.StartOptions().setForceStart(true))
                awaitStatus(definition, ServerStatus.started)
                assertTrue(withContext(Dispatchers.EDT) { isEnabled() })
            }
            typing.cancel()
        }
    }

    @Test
    fun `is cheap enough for every keystroke`() = withServer {
        val calls = 2_000
        val micros = withContext(Dispatchers.EDT) {
            repeat(calls) { isEnabled() }
            val start = System.nanoTime()
            repeat(calls) { isEnabled() }
            (System.nanoTime() - start) / 1_000 / calls
        }
        println("LSPInlineCompletionProvider.isEnabled: $micros us per call")
        // Orders of magnitude above the real cost: this catches I/O or waiting, not a slow machine.
        assertTrue("isEnabled took $micros us", micros < 5_000)
    }

    private suspend fun awaitStatus(definition: MockLanguageServerDefinition, status: ServerStatus) {
        val manager = LanguageServerManager.getInstance(myFixture.project)
        withTimeout(10_000) {
            while (manager.getServerStatus(definition.id) != status) delay(20)
        }
    }

    private fun withServer(block: suspend LSPInlineCompletionTestDSL.(MockLanguageServerDefinition) -> Unit) {
        myFixture.configureByText("file.pl", "use <caret>")
        testInlineCompletion(myFixture, """{ "items": [] }""") {
            registerServer()
            try {
                val definition = LanguageServersRegistry.getInstance().serverDefinitions
                    .filterIsInstance<MockLanguageServerDefinition>().last()
                block(definition)
            } finally {
                unregisterServer()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun isEnabled(): Boolean = LSPInlineCompletionProvider().isEnabled(
        InlineCompletionEvent.DirectCall(myFixture.editor, myFixture.editor.caretModel.currentCaret)
    )
}
