package com.ectex.plugin.handlers;

import org.eclipse.core.commands.ExecutionEvent;

import com.ectex.plugin.editors.EcTeXEditor;
import com.ectex.plugin.views.PdfView;

/** Adds or removes one LaTeX comment prefix in the editor. */
public class CommentHandler extends EcTeXHandler {

	@Override
	protected void execute(EcTeXEditor editor, PdfView view, ExecutionEvent event) {
		if (view == null) {
			editor.commentLines("com.ectex.plugin.commands.comment".equals(event.getCommand().getId()));
		}
	}
}
