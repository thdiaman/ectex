package com.ectex.plugin.editors;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.jface.preference.IPreferenceStore;
import org.eclipse.jface.text.BadLocationException;
import org.eclipse.jface.text.DocumentEvent;
import org.eclipse.jface.text.IDocument;
import org.eclipse.jface.text.IDocumentListener;
import org.eclipse.jface.text.IRegion;
import org.eclipse.jface.text.ITextInputListener;
import org.eclipse.jface.text.Position;
import org.eclipse.jface.text.Region;
import org.eclipse.jface.text.source.Annotation;
import org.eclipse.jface.text.source.projection.IProjectionPosition;
import org.eclipse.jface.text.source.projection.ProjectionAnnotation;
import org.eclipse.jface.text.source.projection.ProjectionAnnotationModel;
import org.eclipse.jface.text.source.projection.ProjectionViewer;
import org.eclipse.jface.util.IPropertyChangeListener;
import org.eclipse.swt.widgets.Display;

import com.ectex.plugin.preferences.PreferenceConstants;

/** Reconciles the editor's projection annotations after edits pause. */
final class LatexFolding implements ITextInputListener, IDocumentListener {

	private static final int DELAY_MILLIS = 250;

	private record OpeningKey(String command, int offset) {
	}

	private static final class FoldPosition extends Position implements IProjectionPosition {
		final String command;
		final int headerLines;

		FoldPosition(LatexFolds.Fold fold, int headerLines) {
			super(fold.start(), fold.end() - fold.start());
			command = fold.command();
			this.headerLines = headerLines;
		}

		@Override
		public IRegion[] computeProjectionRegions(IDocument document) throws BadLocationException {
			int bodyLine = document.getLineOfOffset(getOffset()) + headerLines;
			if (bodyLine >= document.getNumberOfLines()) {
				return null;
			}
			int start = document.getLineOffset(bodyLine);
			int end = getOffset() + getLength();
			return start < end ? new IRegion[] { new Region(start, end - start) } : null;
		}

		@Override
		public int computeCaptionOffset(IDocument document) {
			return 0;
		}
	}

	private final ProjectionViewer viewer;
	private final Display display;
	private final IPreferenceStore preferences;
	private final Runnable refresh = this::scan;
	private final AtomicLong revision = new AtomicLong();
	private final IPropertyChangeListener preferenceListener = event -> {
		if (PreferenceConstants.CODE_FOLDING.equals(event.getProperty())) {
			onDisplay(this::updatePreference);
		}
	};

	private IDocument document;
	private Job job;
	private boolean disposed;
	private Map<ProjectionAnnotation, FoldPosition> annotations = Map.of();

	LatexFolding(ProjectionViewer viewer, IPreferenceStore preferences) {
		this.viewer = viewer;
		this.preferences = preferences;
		display = viewer.getControl().getDisplay();
		viewer.addTextInputListener(this);
		preferences.addPropertyChangeListener(preferenceListener);
		inputDocumentChanged(null, viewer.getDocument());
	}

	@Override
	public void inputDocumentAboutToBeChanged(IDocument previous, IDocument next) {
		cancelRefresh();
		if (document != null) {
			document.removeDocumentListener(this);
		}
		document = null;
		annotations = Map.of();
	}

	@Override
	public void inputDocumentChanged(IDocument previous, IDocument next) {
		document = next;
		if (document != null) {
			document.addDocumentListener(this);
		}
		// ProjectionViewer restores its projection model after the input listener returns.
		display.asyncExec(this::updatePreference);
	}

	@Override
	public void documentAboutToBeChanged(DocumentEvent event) {
		revision.incrementAndGet();
	}

	@Override
	public void documentChanged(DocumentEvent event) {
		revision.incrementAndGet();
		onDisplay(this::scheduleRefresh);
	}

	private void onDisplay(Runnable action) {
		if (Display.getCurrent() == display) {
			action.run();
		} else if (!display.isDisposed()) {
			display.asyncExec(action);
		}
	}

	private void updatePreference() {
		if (disposed || document == null) {
			return;
		}
		if (preferences.getBoolean(PreferenceConstants.CODE_FOLDING)) {
			viewer.enableProjection();
			scheduleRefresh();
		} else {
			cancelRefresh();
			viewer.disableProjection();
			annotations = Map.of();
		}
	}

	private void scheduleRefresh() {
		if (disposed || document == null || !viewer.isProjectionMode()) {
			return;
		}
		display.timerExec(-1, refresh);
		display.timerExec(DELAY_MILLIS, refresh);
	}

	private void cancelRefresh() {
		revision.incrementAndGet();
		display.timerExec(-1, refresh);
		if (job != null) {
			job.cancel();
			job = null;
		}
	}

	private void scan() {
		if (disposed || document == null || !viewer.isProjectionMode()) {
			return;
		}
		if (job != null) {
			job.cancel();
		}
		long version = revision.get();
		String snapshot = document.get();
		job = Job.create("Find LaTeX folds", monitor -> {
			List<LatexFolds.Fold> folds = LatexFolds.find(snapshot);
			if (!monitor.isCanceled() && version == revision.get() && !display.isDisposed()) {
				display.asyncExec(() -> {
					if (!disposed && version == revision.get() && viewer.isProjectionMode()) {
						updateAnnotations(folds, version);
					}
				});
			}
		});
		job.setSystem(true);
		job.schedule();
	}

	private void updateAnnotations(List<LatexFolds.Fold> folds, long version) {
		ProjectionAnnotationModel model = viewer.getProjectionAnnotationModel();
		Map<OpeningKey, ProjectionAnnotation> previous = new HashMap<>();
		List<ProjectionAnnotation> removed = new ArrayList<>();
		annotations.forEach((annotation, position) -> {
			if (model.getPosition(annotation) == position) {
				removed.add(annotation);
				if (!position.isDeleted()) {
					previous.put(new OpeningKey(position.command, position.getOffset()), annotation);
				}
			}
		});
		Map<ProjectionAnnotation, FoldPosition> next = new HashMap<>();
		Map<ProjectionAnnotation, Position> added = new HashMap<>();
		for (LatexFolds.Fold fold : folds) {
			try {
				int headerLines = document.getLineOfOffset(fold.body()) - document.getLineOfOffset(fold.start());
				ProjectionAnnotation existing = previous.get(new OpeningKey(fold.command(), fold.start()));
				FoldPosition old = existing == null ? null : annotations.get(existing);
				if (old != null && old.getOffset() + old.getLength() == fold.end() && old.headerLines == headerLines) {
					next.put(existing, old);
				} else {
					ProjectionAnnotation annotation = new ProjectionAnnotation(existing != null && existing.isCollapsed());
					FoldPosition position = new FoldPosition(fold, headerLines);
					added.put(annotation, position);
					next.put(annotation, position);
				}
			} catch (BadLocationException e) {
				// The file buffer was updated during reconciliation; the next scan uses the new text.
				return;
			}
		}
		removed.removeIf(next::containsKey);
		if (version != revision.get()) {
			return;
		}
		if (!removed.isEmpty() || !added.isEmpty()) {
			model.modifyAnnotations(removed.toArray(Annotation[]::new), added, null);
		}
		annotations = next;
	}

	void dispose() {
		disposed = true;
		inputDocumentAboutToBeChanged(document, null);
		viewer.removeTextInputListener(this);
		preferences.removePropertyChangeListener(preferenceListener);
	}
}
