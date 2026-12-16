package com.ectex.plugin.editors;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Finds foldable source ranges in a snapshot of one LaTeX file. */
final class LatexFolds {

	private static final int APPENDIX = -1;
	private static final int BIBLIOGRAPHY = -2;
	private static final Map<String, Integer> HEADINGS = Map.of("part", 0, "chapter", 1, "section", 2,
			"subsection", 3, "subsubsection", 4, "paragraph", 5, "subparagraph", 6,
			"appendix", APPENDIX, "bibliography", BIBLIOGRAPHY);
	private static final Set<String> LITERAL = Set.of("verbatim", "verbatim*", "Verbatim", "lstlisting", "minted");

	record Fold(String command, int start, int body, int end) {
	}

	private record Opening(String command, int start, int line, int body) {
	}

	private record Heading(Opening opening, int level) {
	}

	private static final class Scope {
		final String name;
		final Opening opening;
		final Scope enclosing;
		final Scope previousWithName;
		final Deque<Heading> headings = new ArrayDeque<>();

		Scope(String name, Opening opening, Scope enclosing, Scope previousWithName) {
			this.name = name;
			this.opening = opening;
			this.enclosing = enclosing;
			this.previousWithName = previousWithName;
		}
	}

	private final Cursor cursor;
	private final Map<Integer, Fold> foldsByLine = new HashMap<>();
	private final Map<String, Scope> openEnvironments = new HashMap<>();
	private Scope scope = new Scope("", null, null, null);

	private LatexFolds(String text) {
		cursor = new Cursor(text);
	}

	static List<Fold> find(String text) {
		return new LatexFolds(text).scan();
	}

	private List<Fold> scan() {
		while (cursor.hasNext()) {
			if (cursor.at('%')) {
				cursor.skipLine();
			} else if (cursor.at('\\')) {
				readCommand();
			} else {
				cursor.advance();
			}
		}
		finishOpenHeadings(cursor.offset);
		return List.copyOf(foldsByLine.values());
	}

	private void readCommand() {
		int start = cursor.offset;
		int line = cursor.lineStart;
		boolean firstOnLine = cursor.firstOnLine;
		String command = cursor.command();
		switch (command) {
		case "verb" -> skipVerb();
		case "begin", "end" -> readEnvironment(command.equals("begin"), start, line);
		default -> {
			Integer level = HEADINGS.get(command);
			if (level != null && firstOnLine) {
				readHeading(command, level, start, line);
			}
		}
		}
	}

	private void readHeading(String command, int level, int start, int line) {
		if (level != APPENDIX) {
			if (level != BIBLIOGRAPHY && cursor.at('*')) {
				cursor.advance();
			}
			cursor.skipLayout();
			if (level != BIBLIOGRAPHY && cursor.at('[')) {
				if (!cursor.readArgument(']')) {
					return;
				}
				cursor.skipLayout();
			}
			if (!cursor.at('{') || !cursor.readArgument('}')) {
				return;
			}
		}
		finishHeadings(scope, line, level);
		scope.headings.push(new Heading(new Opening(command, start, line, cursor.afterLine()), level));
	}

	private void finishHeadings(Scope target, int end, int nextLevel) {
		while (!target.headings.isEmpty()
				&& (target.headings.peek().level() >= nextLevel || target.headings.peek().level() == BIBLIOGRAPHY)) {
			add(target.headings.pop().opening(), end);
		}
	}

	private void finishOpenHeadings(int end) {
		for (Scope remaining = scope; remaining != null; remaining = remaining.enclosing) {
			finishHeadings(remaining, end, BIBLIOGRAPHY);
		}
	}

	private void readEnvironment(boolean begin, int start, int line) {
		cursor.skipLayout();
		if (!cursor.at('{')) {
			return;
		}
		cursor.advance();
		int nameStart = cursor.offset;
		while (cursor.hasNext() && !Character.isWhitespace(cursor.current())
				&& "{}\\%".indexOf(cursor.current()) < 0) {
			cursor.advance();
		}
		if (!cursor.at('}') || cursor.offset == nameStart) {
			return;
		}
		String name = cursor.text.substring(nameStart, cursor.offset);
		cursor.advance();
		if (begin) {
			Opening opening = new Opening("begin{" + name + "}", start, line, cursor.afterLine());
			scope = new Scope(name, opening, scope, openEnvironments.get(name));
			openEnvironments.put(name, scope);
			if (LITERAL.contains(name)) {
				skipLiteral(name);
			}
		} else {
			closeEnvironment(name, line);
		}
	}

	private void closeEnvironment(String name, int line) {
		Scope closing = openEnvironments.get(name);
		if (closing == null) {
			if ("document".equals(name)) {
				finishOpenHeadings(line);
			}
			return;
		}
		while (scope != closing.enclosing) {
			finishHeadings(scope, line, BIBLIOGRAPHY);
			if (scope.previousWithName == null) {
				openEnvironments.remove(scope.name);
			} else {
				openEnvironments.put(scope.name, scope.previousWithName);
			}
			scope = scope.enclosing;
		}
		if (!"document".equals(name)) {
			add(closing.opening, line);
		}
	}

	private void skipLiteral(String name) {
		String terminator = "\\end{" + name + "}";
		while (cursor.hasNext()) {
			if (cursor.firstOnLine && cursor.text.startsWith(terminator, cursor.offset)) {
				return;
			}
			cursor.advance();
		}
	}

	private void skipVerb() {
		if (cursor.at('*')) {
			cursor.advance();
		}
		if (!cursor.hasNext() || Character.isWhitespace(cursor.current())) {
			return;
		}
		char delimiter = cursor.current();
		cursor.advance();
		while (cursor.hasNext() && !cursor.atLineBreak() && !cursor.at(delimiter)) {
			cursor.advance();
		}
		if (cursor.at(delimiter)) {
			cursor.advance();
		}
	}

	private void add(Opening opening, int end) {
		if (opening.body() < end) {
			Fold fold = new Fold(opening.command(), opening.start(), opening.body(), end);
			// Eclipse's ruler has room for one marker on a line. Keep the outer range.
			foldsByLine.merge(opening.line(), fold, (a, b) -> a.end() >= b.end() ? a : b);
		}
	}

	private static final class Cursor {
		final String text;
		int offset;
		int lineStart;
		int nextLine;
		boolean firstOnLine = true;

		Cursor(String text) {
			this.text = text;
		}

		boolean hasNext() {
			return offset < text.length();
		}

		char current() {
			return text.charAt(offset);
		}

		boolean at(char ch) {
			return hasNext() && current() == ch;
		}

		boolean atLineBreak() {
			return at('\r') || at('\n');
		}

		void advance() {
			char ch = text.charAt(offset++);
			if (ch == '\n' || (ch == '\r' && !at('\n'))) {
				lineStart = offset;
				firstOnLine = true;
			} else if (!Character.isWhitespace(ch)) {
				firstOnLine = false;
			}
		}

		int afterLine() {
			if (nextLine <= offset) {
				nextLine = offset;
				while (nextLine < text.length() && text.charAt(nextLine) != '\r' && text.charAt(nextLine) != '\n') {
					nextLine++;
				}
				if (nextLine < text.length() && text.charAt(nextLine++) == '\r'
						&& nextLine < text.length() && text.charAt(nextLine) == '\n') {
					nextLine++;
				}
			}
			return nextLine;
		}

		String command() {
			advance();
			int start = offset;
			while (hasNext() && (Character.isLetter(current()) || at('@'))) {
				advance();
			}
			if (offset == start && hasNext() && !atLineBreak()) {
				advance(); // a control symbol, such as \% or \\
			}
			return text.substring(start, offset);
		}

		void skipLine() {
			while (hasNext() && !atLineBreak()) {
				advance();
			}
		}

		void skipLayout() {
			while (hasNext()) {
				if (at('%')) {
					skipLine();
				} else if (Character.isWhitespace(current())) {
					advance();
				} else {
					return;
				}
			}
		}

		boolean readArgument(char closing) {
			advance();
			int braces = closing == '}' ? 1 : 0;
			while (hasNext()) {
				if (at('%')) {
					skipLine();
					continue;
				}
				if (at('\\')) {
					int start = offset;
					boolean newLine = firstOnLine;
					String name = command();
					if (newLine && (HEADINGS.containsKey(name) || "begin".equals(name) || "end".equals(name))) {
						// Recover when an unfinished title would otherwise swallow the next block.
						offset = start;
						firstOnLine = true;
						return false;
					}
					continue;
				}
				char ch = current();
				advance();
				if (ch == '{') {
					braces++;
				} else if (ch == '}' && braces > 0) {
					braces--;
					if (closing == '}' && braces == 0) {
						return true;
					}
				} else if (ch == closing && braces == 0) {
					return true;
				}
			}
			return false;
		}
	}
}
