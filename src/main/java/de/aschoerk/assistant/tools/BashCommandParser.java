package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.tools.bash.BashLexer;
import de.aschoerk.assistant.tools.bash.BashParser;
import org.antlr.v4.runtime.BaseErrorListener;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.RecognitionException;
import org.antlr.v4.runtime.Recognizer;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.TerminalNode;

import java.util.ArrayList;
import java.util.List;

/**
 * Splits a bash command line into its command parts using the ANTLR grammar in
 * {@code src/main/antlr4/de/aschoerk/assistant/tools/bash}.
 *
 * <p>The grammar is a pure-Java parser (no native libraries). It understands quoting,
 * command substitution, redirections, pipelines, {@code &&}/{@code ||} chains,
 * subshells, brace groups and compound commands, so a part is never split at an
 * operator that is really inside a quoted string or a substitution.</p>
 *
 * <p>The result is the list of <em>simple commands</em> (the actual invocations such as
 * {@code git status} or {@code grep foo}) together with the operator that follows each
 * one. Compound constructs (loops, conditionals, subshells, brace groups) are expanded
 * into the simple commands they contain, so {@code if [ -f x ]; then echo y; fi} yields
 * {@code [ -f x ]} and {@code echo y}. A command substitution stays part of the command
 * that contains it: {@code echo $(id)} is one part, not {@code echo} plus {@code id}.</p>
 */
public final class BashCommandParser {

    private BashCommandParser() {
    }

    /**
     * One simple command of a command line, together with the operator that follows it
     * ({@code |}, {@code |&}, {@code &&}, {@code ||}, {@code ;}, {@code &} or {@code ""}
     * for the last part).
     */
    public record Part(String text, String separator) {
    }

    /**
     * The simple commands of {@code command} in order, or {@code null} when the line
     * cannot be parsed (a syntax error) or contains no command.
     */
    public static List<Part> parts(String command) {
        if (command == null || command.isBlank()) {
            return null;
        }
        Parsed parsed = parse(command);
        if (parsed == null) {
            return null;
        }
        List<Part> parts = new ArrayList<>();
        if (!collect(parsed.program(), parsed.tokens(), command, parts)) {
            return null;
        }
        return parts.isEmpty() ? null : parts;
    }

    /**
     * The raw ANTLR parse tree of {@code command}, or {@code null} on a syntax error.
     * Exposed for callers that need the full syntax tree rather than just the parts.
     */
    public static BashParser.ProgramContext parseTree(String command) {
        if (command == null || command.isBlank()) {
            return null;
        }
        Parsed parsed = parse(command);
        return parsed == null ? null : parsed.program();
    }

    private record Parsed(BashParser.ProgramContext program, CommonTokenStream tokens) {
    }

    /** Parses {@code command}, returning {@code null} on any syntax error. */
    private static Parsed parse(String command) {
        BashLexer lexer = new BashLexer(CharStreams.fromString(command));
        lexer.removeErrorListeners();
        CommonTokenStream tokens = new CommonTokenStream(lexer);
        BashParser parser = new BashParser(tokens);
        parser.removeErrorListeners();
        final boolean[] failed = {false};
        BaseErrorListener listener = new BaseErrorListener() {
            @Override
            public void syntaxError(Recognizer<?, ?> recognizer, Object offendingSymbol,
                                    int line, int charPositionInLine, String msg,
                                    RecognitionException e) {
                failed[0] = true;
            }
        };
        lexer.addErrorListener(listener);
        parser.addErrorListener(listener);
        BashParser.ProgramContext program = parser.program();
        tokens.fill();
        return failed[0] ? null : new Parsed(program, tokens);
    }

    /**
     * Walks the tree and appends every simple command. Compound commands are expanded;
     * command substitutions are not (the enclosing simple command already contains them).
     */
    private static boolean collect(ParseTree node, CommonTokenStream tokens,
                                   String source, List<Part> out) {
        if (node instanceof BashParser.SimpleCommandContext simple) {
            String text = text(simple, source);
            if (text.isEmpty()) {
                return false;
            }
            out.add(new Part(text, separatorAfter(simple, tokens)));
            return true;
        }
        if (node instanceof BashParser.CommandSubstitutionContext
            || node instanceof BashParser.ProcessSubstitutionContext
            || node instanceof BashParser.ArithmeticSubstitutionContext
            || node instanceof BashParser.BacktickContentContext
            || node instanceof BashParser.HeredocContext) {
            // The enclosing simple command already captured this text; do not descend.
            return true;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (!collect(node.getChild(i), tokens, source, out)) {
                return false;
            }
        }
        return true;
    }

    /** The source text of a node, trimmed. */
    private static String text(ParseTree node, String source) {
        if (node instanceof TerminalNode terminal) {
            return terminal.getText();
        }
        int start = startIndex(node);
        int stop = stopIndex(node);
        if (start < 0 || stop < start || stop >= source.length()) {
            return node.getText();
        }
        return source.substring(start, stop + 1).trim();
    }

    /**
     * The operator that follows a simple command, taken from the next visible token after
     * the command's last token. Returns {@code ""} when the command is the last part.
     */
    private static String separatorAfter(ParseTree node, CommonTokenStream tokens) {
        Token last = lastToken(node);
        if (last == null) {
            return "";
        }
        for (int i = last.getTokenIndex() + 1; i < tokens.size(); i++) {
            Token next = tokens.get(i);
            if (next.getChannel() != Token.DEFAULT_CHANNEL) {
                continue;
            }
            return switch (next.getText()) {
                case "&&", "||", "|&", "|", ";", "&" -> next.getText();
                default -> "";
            };
        }
        return "";
    }

    private static int startIndex(ParseTree node) {
        if (node instanceof TerminalNode terminal) {
            return terminal.getSymbol().getStartIndex();
        }
        if (node instanceof org.antlr.v4.runtime.ParserRuleContext ctx) {
            return ctx.getStart().getStartIndex();
        }
        return -1;
    }

    private static int stopIndex(ParseTree node) {
        if (node instanceof TerminalNode terminal) {
            return terminal.getSymbol().getStopIndex();
        }
        if (node instanceof org.antlr.v4.runtime.ParserRuleContext ctx) {
            return ctx.getStop().getStopIndex();
        }
        return -1;
    }

    private static Token lastToken(ParseTree node) {
        if (node instanceof TerminalNode terminal) {
            return terminal.getSymbol();
        }
        if (node instanceof org.antlr.v4.runtime.ParserRuleContext ctx) {
            return ctx.getStop();
        }
        return null;
    }
}
