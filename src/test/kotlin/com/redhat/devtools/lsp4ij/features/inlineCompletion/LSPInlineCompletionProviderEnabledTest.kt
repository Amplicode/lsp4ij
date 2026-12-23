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
import com.intellij.openapi.application.EDT
import com.redhat.devtools.lsp4ij.fixtures.LSPInlineCompletionTestCase
import com.redhat.devtools.lsp4ij.fixtures.testInlineCompletion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

/**
 * The platform takes the first inline completion provider whose `isEnabled` is true and never falls back, so
 * [LSPInlineCompletionProvider] must step aside in a file without a language server that supports inline completion.
 */
@RunWith(JUnit4::class)
class LSPInlineCompletionProviderEnabledTest : LSPInlineCompletionTestCase("*.pl") {

    @Test
    fun `disabled in a file without an inline completion language server`() {
        myFixture.configureByText("file.txt", "use <caret>")
        val enabled = runOnEdt { LSPInlineCompletionProvider().isEnabled(directCall()) }
        assertFalse(enabled)
    }

    @Test
    fun `enabled in a file of a started inline completion language server`() {
        myFixture.configureByText("file.pl", "use <caret>")
        testInlineCompletion(myFixture, """{ "items": [] }""") {
            registerServer()
            try {
                val enabled = withContext(Dispatchers.EDT) { LSPInlineCompletionProvider().isEnabled(directCall()) }
                assertTrue(enabled)
            } finally {
                unregisterServer()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun directCall(): InlineCompletionEvent =
        InlineCompletionEvent.DirectCall(myFixture.editor, myFixture.editor.caretModel.currentCaret)

    private fun <T> runOnEdt(block: () -> T): T {
        var result: T? = null
        com.intellij.openapi.application.ApplicationManager.getApplication().invokeAndWait { result = block() }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }
}
