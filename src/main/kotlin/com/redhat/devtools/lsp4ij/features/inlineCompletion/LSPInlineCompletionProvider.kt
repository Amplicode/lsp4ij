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

import com.intellij.codeInsight.inline.completion.DebouncedInlineCompletionProvider
import com.intellij.codeInsight.inline.completion.InlineCompletionEvent
import com.intellij.codeInsight.inline.completion.InlineCompletionProviderID
import com.intellij.codeInsight.inline.completion.InlineCompletionRequest
import com.intellij.codeInsight.inline.completion.elements.InlineCompletionGrayTextElement
import com.intellij.codeInsight.inline.completion.elements.InlineCompletionSkipTextElement
import com.intellij.codeInsight.inline.completion.suggestion.InlineCompletionSuggestion
import com.intellij.codeInsight.inline.completion.suggestion.InlineCompletionVariant
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.application.readAction
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.redhat.devtools.lsp4ij.LSPFileSupport
import com.redhat.devtools.lsp4ij.LSPIJUtils
import com.redhat.devtools.lsp4ij.LanguageServiceAccessor
import com.intellij.openapi.progress.util.ProgressIndicatorUtils
import com.redhat.devtools.lsp4ij.internal.CompletableFutures.isDoneNormally
import kotlinx.coroutines.flow.asFlow
import org.eclipse.lsp4j.TextDocumentIdentifier
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * LSP Inline Completion Provider that integrates with IntelliJ's inline completion API
 * to provide AI-assisted code completion via Language Server Protocol.
 *
 * Uses DebouncedInlineCompletionProvider for automatic debouncing of requests.
 * The provider waits for typing to pause before requesting completions from LSP,
 * avoiding excessive server calls during rapid typing.
 *
 * @since LSP 3.18.0
 */
class LSPInlineCompletionProvider : DebouncedInlineCompletionProvider() {

    companion object {
        private val logger = Logger.getInstance(LSPInlineCompletionProvider::class.java)
        private val DEBOUNCE_DELAY = 300.milliseconds

        /**
         * Whether a started language server of [file] has the inline completion feature enabled and supported.
         *
         * In-memory only (the started servers and the file's server mappings), so it is cheap enough for the EDT.
         */
        private fun hasInlineCompletionServer(file: PsiFile): Boolean =
            LanguageServiceAccessor.getInstance(file.project).hasAny(file) { ls ->
                ls.clientFeatures.inlineCompletionFeature.isEnabled(file) &&
                        ls.clientFeatures.inlineCompletionFeature.isSupported(file)
            }
    }

    override val id: InlineCompletionProviderID = InlineCompletionProviderID("LSPInlineCompletionProvider")

    override suspend fun getDebounceDelay(request: InlineCompletionRequest): Duration {
        // No delay for explicit invocations (e.g., manual trigger)
        if (request.event is InlineCompletionEvent.DirectCall) {
            return Duration.ZERO
        }
        return DEBOUNCE_DELAY
    }

    override suspend fun getSuggestionDebounced(request: InlineCompletionRequest): InlineCompletionSuggestion {
        // Checked again: the server may have stopped between isEnabled and this debounced request
        val file = request.file
        if (!hasInlineCompletionServer(file)) {
            return InlineCompletionSuggestion.Empty
        }

        // Create LSP params (must be done in read action)
        val document = request.document
        val offset = request.endOffset
        val (position, textDocument) = readAction {
            val pos = LSPIJUtils.toPosition(offset, document)
            val doc = TextDocumentIdentifier(LSPIJUtils.toUri(file).toString())
            Pair(pos, doc)
        }

        val params = LSPInlineCompletionParams(textDocument, position, offset)

        // Get inline completions from language servers via LSPFileSupport
        val support = LSPFileSupport.getSupport(file).inlineCompletionSupport
        val future = support.getInlineCompletions(params)

        try {
            ProgressIndicatorUtils.awaitWithCheckCanceled(future)

            if (!isDoneNormally(future)) {
                return InlineCompletionSuggestion.Empty
            }

            val completions = future.get()
            if (completions.isEmpty()) {
                return InlineCompletionSuggestion.Empty
            }

            // Convert LSP completions to InlineCompletionVariants
            val allItems = completions.flatMap { completion ->
                if (completion.inlineCompletion().isLeft) {
                    completion.inlineCompletion().left
                } else {
                    completion.inlineCompletion().right.items
                }
            }

            if (allItems.isEmpty()) {
                return InlineCompletionSuggestion.Empty
            }

            // Create variants from LSP items (supports multiple alternative suggestions)
            val variants = allItems.mapNotNull { item ->
                val insertText = when {
                    item.insertText.isLeft -> item.insertText.left
                    item.insertText.isRight -> item.insertText.right.value
                    else -> null
                }

                if (insertText.isNullOrBlank()) {
                    null
                } else {
                    // Build elements list considering the range
                    val elements = buildList {
                        var textToDisplay = insertText

                        if (item.range != null) {
                            // Get the range that will be replaced
                            val range = item.range
                            val (startOffset, endOffset) = readAction {
                                val startOffset = LSPIJUtils.toOffset(range.start, document)
                                val endOffset = LSPIJUtils.toOffset(range.end, document)
                                Pair(startOffset, endOffset)
                            }

                            // If the range starts before current offset,
                            // the insertText likely contains text already typed
                            if (startOffset < offset && offset <= endOffset) {
                                val alreadyTypedLength = offset - startOffset
                                if (alreadyTypedLength < insertText.length) {
                                    // Skip the part of insertText that corresponds to already typed text
                                    textToDisplay = insertText.substring(alreadyTypedLength)
                                }
                            }

                            // If the range ends after current offset, skip that existing text (it will be replaced)
                            if (endOffset > offset) {
                                val skipText = readAction {
                                    document.getText(com.intellij.openapi.util.TextRange(offset, endOffset))
                                }
                                if (skipText.isNotEmpty()) {
                                    add(InlineCompletionSkipTextElement(skipText))
                                }
                            }
                        }

                        // Add the new text (adjusted if range starts before offset)
                        if (textToDisplay.isNotEmpty()) {
                            add(InlineCompletionGrayTextElement(textToDisplay))
                        }
                    }

                    if (elements.isEmpty()) {
                        null
                    } else {
                        InlineCompletionVariant.build(elements = elements.asFlow())
                    }
                }
            }
            if (variants.isEmpty()) {
                return InlineCompletionSuggestion.Empty
            }

            // Return a suggestion that can provide multiple variants
            return object : InlineCompletionSuggestion {
                override suspend fun getVariants(): List<InlineCompletionVariant> = variants
            }

        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: CancellationException) {
            throw e;
        } catch (e: ExecutionException) {
            logger.error("Error while consuming LSP 'textDocument/inlineCompletion' request", e)
            return InlineCompletionSuggestion.Empty
        }
    }

    /**
     * The platform serves an event with the FIRST provider whose `isEnabled` is true and never falls back to the next
     * one when the suggestion is empty. So this must say yes only when a language server of the file can actually
     * answer: otherwise LSP4IJ would silence every other inline completion provider (e.g. Full Line completion) in
     * every file without such a server.
     *
     * Runs on the EDT for every keystroke: the check is in-memory, no I/O and no server start.
     */
    override fun isEnabled(event: InlineCompletionEvent): Boolean {
        val editor = when (event) {
            is InlineCompletionEvent.DocumentChange -> event.editor
            is InlineCompletionEvent.DirectCall -> event.editor
            else -> return false
        }
        val project = editor.project ?: return false
        return ReadAction.compute<Boolean, RuntimeException> {
            val file = PsiDocumentManager.getInstance(project).getPsiFile(editor.document)
            file != null && hasInlineCompletionServer(file)
        }
    }
}
