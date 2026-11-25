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
package com.redhat.devtools.lsp4ij.features.diagnostics;

import com.intellij.codeInsight.daemon.impl.HighlightInfo;
import com.intellij.codeInsight.daemon.impl.UpdateHighlightersUtil;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.markup.RangeHighlighter;
import com.intellij.openapi.roots.ModuleRootEvent;
import com.intellij.openapi.roots.ModuleRootListener;
import com.intellij.openapi.util.registry.Registry;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiFile;
import com.intellij.util.Alarm;
import com.intellij.util.concurrency.AppExecutorUtil;
import com.redhat.devtools.lsp4ij.LSPIJUtils;
import com.redhat.devtools.lsp4ij.LanguageServiceAccessor;
import com.redhat.devtools.lsp4ij.OpenedDocument;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Service that applies LSP diagnostics reactively when the server sends publishDiagnostics.
 *
 * <p>This is the ONLY way diagnostics are applied in normal editor mode (not batch).
 * This avoids flicker when typing because diagnostics are always up-to-date.</p>
 */
@Service(Service.Level.PROJECT)
public final class LSPDiagnosticsApplier implements Disposable {

    public static volatile int GROUP_ID = -1;

    private final Project project;

    /**
     * Registry key: keep the applied diagnostics in step with the code insight context of the file.
     *
     * <p>Since 2025.x a highlighter belongs to a code insight context (the module of the file, or a default
     * one while the file has none), and an editor renders only the highlighters of the context it shows.
     * {@link UpdateHighlightersUtil} reuses and removes only the highlighters of the context current at the
     * time of the call, so a diagnostic applied before the file got its module (a project whose module is
     * created after the editor opened) stays in the markup with the old context: not drawn, yet counted by
     * the problem solver, and never replaced because the server keeps publishing the same diagnostic. Its
     * twin from the new context appears next to it once the diagnostics change.</p>
     *
     * <p>With the key on, every application removes the highlighters the previous one left in this project and
     * did not get reused, whatever their context, and a roots change (a module added, removed or re-rooted)
     * applies the diagnostics of every opened document again, once the burst of changes settles. Off by
     * default: nothing is remembered and nothing extra runs — the previous behaviour.</p>
     */
    public static final String CONTEXT_AWARE_KEY = "lsp4ij.diagnostics.contextAware";

    private static final int ROOTS_CHANGE_DELAY_MS = 500;

    private final Alarm refreshAlarm = new Alarm(Alarm.ThreadToUse.POOLED_THREAD, this);

    /**
     * The highlighters the previous application left on each document of this project, kept only with
     * {@link #CONTEXT_AWARE_KEY} on. All LSP diagnostics of a document are one group ({@link #GROUP_ID}), so
     * one set per document is enough. Per project, since a document is shared by every project that opens it
     * while its markup is not; read and written on the EDT only.
     */
    private final Map<Document, Set<RangeHighlighter>> appliedHighlighters = new WeakHashMap<>();

    public LSPDiagnosticsApplier(@NotNull Project project) {
        this.project = project;
        project.getMessageBus().connect(this).subscribe(ModuleRootListener.TOPIC, new ModuleRootListener() {
            @Override
            public void rootsChanged(@NotNull ModuleRootEvent event) {
                if (isContextAware()) {
                    // Roots change in bursts (project load, npm install, exclusions), and the file is bound to
                    // its new context only after the change is through: apply once, after it settles.
                    refreshAlarm.cancelAllRequests();
                    refreshAlarm.addRequest(LSPDiagnosticsApplier.this::refreshOpenedDocuments, ROOTS_CHANGE_DELAY_MS);
                }
            }
        });
    }

    private static boolean isContextAware() {
        try {
            return Registry.is(CONTEXT_AWARE_KEY, false);
        } catch (Exception e) {
            return false;
        }
    }

    /** Applies the diagnostics of every document a started server has open again. */
    private void refreshOpenedDocuments() {
        if (project.isDisposed()) {
            return;
        }
        for (var server : LanguageServiceAccessor.getInstance(project).getStartedServers()) {
            for (OpenedDocument openedDocument : server.getOpenedDocuments()) {
                VirtualFile file = openedDocument.getFile();
                if (file != null && file.isValid()) {
                    scheduleRefresh(file, null);
                }
            }
        }
    }

    @NotNull
    public static LSPDiagnosticsApplier getInstance(@NotNull Project project) {
        return project.getService(LSPDiagnosticsApplier.class);
    }

    public void scheduleRefresh(@NotNull VirtualFile file,
                                @Nullable Document document) {
        scheduleRefresh(file, null, document);
    }

    public void scheduleRefresh(@NotNull PsiFile file,
                                @NotNull Document document) {
        scheduleRefresh(null, file, document);
    }

    /**
     * Schedule a reactive refresh of diagnostics for the given file.
     * Called when the server sends publishDiagnostics notification.
     */
    private void scheduleRefresh(@Nullable VirtualFile file,
                                 @Nullable PsiFile psiFile,
                                 @Nullable Document document) {
        if (project.isDisposed() || GROUP_ID == -1) {
            return;
        }

        // Capture Document modification stamp as early as possible to detect changes
        Long modificationStamp = document != null ? document.getModificationStamp() : null;
        ReadAction
                .nonBlocking(() -> collectDiagnostics(file, psiFile, document, modificationStamp))
                .coalesceBy(this, file != null ? file : psiFile)
                .finishOnUiThread(ModalityState.defaultModalityState(), highlights -> {
                    if (highlights != null && !project.isDisposed()) {
                        applyHighlights(highlights);
                    }
                })
                .submit(AppExecutorUtil.getAppExecutorService());
    }

    private static class HighlightsToApply {
        final Document document;
        final List<HighlightInfo> highlights;
        final int groupId;
        final long modificationStamp;

        HighlightsToApply(@NotNull Document document,
                          @NotNull List<HighlightInfo> highlights,
                          int groupId,
                          long modificationStamp) {
            this.document = document;
            this.highlights = highlights;
            this.groupId = groupId;
            this.modificationStamp = modificationStamp;
        }
    }

    @Nullable
    private HighlightsToApply collectDiagnostics(@Nullable VirtualFile file,
                                                 @Nullable PsiFile psiFile,
                                                 @Nullable Document document,
                                                 @Nullable Long modificationStamp) {
        if (project.isDisposed() || GROUP_ID == -1) {
            return null;
        }

        if (file != null) {
            psiFile = LSPIJUtils.getPsiFile(file, project);
            if (psiFile == null) {
                return null;
            }
            document = LSPIJUtils.getDocument(psiFile);
            if (document == null) {
                return null;
            }
            // Capture stamp here since it wasn't provided
            if (modificationStamp == null) {
                modificationStamp = document.getModificationStamp();
            }
        }

        // Collect diagnostics
        LSPDiagnosticsCollector collector = new LSPDiagnosticsCollector(psiFile);
        List<HighlightInfo> highlights = collector.collect();
        if (highlights == null) {
            highlights = List.of();
        }

        return new HighlightsToApply(document, highlights, GROUP_ID, modificationStamp);
    }

    @SuppressWarnings("deprecation")
    private void applyHighlights(@NotNull HighlightsToApply data) {
        // Check if document was modified since we collected diagnostics
        // If modified, skip applying stale diagnostics to avoid flicker
        if (data.document.getModificationStamp() != data.modificationStamp) {
            return;
        }

        UpdateHighlightersUtil.setHighlightersToEditor(
                project,
                data.document,
                0,
                data.document.getTextLength(),
                data.highlights,
                null,
                data.groupId
        );

        if (isContextAware()) {
            removeStaleHighlighters(data);
        } else if (!appliedHighlighters.isEmpty()) {
            appliedHighlighters.clear();
        }
    }

    /**
     * Remembers the highlighters of this application and removes those the previous application left that
     * this one did not reuse — those of another code insight context, which {@link UpdateHighlightersUtil}
     * neither sees nor removes. See {@link #CONTEXT_AWARE_KEY}.
     */
    private void removeStaleHighlighters(@NotNull HighlightsToApply data) {
        Set<RangeHighlighter> current = Collections.newSetFromMap(new IdentityHashMap<>());
        for (HighlightInfo info : data.highlights) {
            RangeHighlighter highlighter = info.getHighlighter();
            if (highlighter != null && highlighter.isValid()) {
                current.add(highlighter);
            }
        }
        Set<RangeHighlighter> previous = current.isEmpty()
                ? appliedHighlighters.remove(data.document)
                : appliedHighlighters.put(data.document, current);
        if (previous != null) {
            for (RangeHighlighter highlighter : previous) {
                if (!current.contains(highlighter) && highlighter.isValid()) {
                    highlighter.dispose();
                }
            }
        }
    }

    @Override
    public void dispose() {
        appliedHighlighters.clear();
    }
}
