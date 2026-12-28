package io.floci.aws.services.athena;

import io.trino.grammar.sql.SqlBaseLexer;
import io.trino.grammar.sql.SqlBaseParser;
import io.trino.grammar.sql.SqlBaseParser.ArrayTypeContext;
import io.trino.grammar.sql.SqlBaseParser.CastContext;
import io.trino.grammar.sql.SqlBaseParser.DateTimeTypeContext;
import io.trino.grammar.sql.SqlBaseParser.GenericTypeContext;
import io.trino.grammar.sql.SqlBaseParser.LegacyArrayTypeContext;
import io.trino.grammar.sql.SqlBaseParser.LegacyMapTypeContext;
import io.trino.grammar.sql.SqlBaseParser.RowFieldContext;
import io.trino.grammar.sql.SqlBaseParser.RowTypeContext;
import io.trino.grammar.sql.SqlBaseParser.TypeContext;
import org.antlr.v4.runtime.BailErrorStrategy;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.atn.PredictionMode;
import org.antlr.v4.runtime.misc.ParseCancellationException;
import org.antlr.v4.runtime.tree.ParseTree;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Writes the types of a statement's casts in DuckDB's syntax, from the tree Trino's own grammar gives the statement.
 * A node with a rule here is written by it and any other as it stands in the text, so a construct without a rule
 * reaches DuckDB unchanged, comments and spacing included.
 */
final class TrinoCastTranslator {

    private final String sql;
    private final boolean supplementary;
    private final StringBuilder out;

    private TrinoCastTranslator(String sql) {
        this.sql = sql;
        this.supplementary = sql.codePointCount(0, sql.length()) != sql.length();
        this.out = new StringBuilder(sql.length() + 16);
    }

    /** {@code sql} with its cast types in DuckDB's syntax, or empty when Trino's grammar does not read it. */
    static Optional<String> translate(String sql) {
        try {
            TrinoCastTranslator translator = new TrinoCastTranslator(sql);
            translator.writeWithin(parse(sql), 0, sql.length());
            return Optional.of(translator.out.toString());
        } catch (ParseCancellationException | StackOverflowError unreadable) {
            // A chain of thousands of operators nests as deep in the tree, past the stack of a thread.
            return Optional.empty();
        }
    }

    /** The tree of {@code sql}, by the faster SLL prediction when that reads it and by full LL otherwise. */
    static ParserRuleContext parse(String sql) {
        SqlBaseLexer lexer = new SqlBaseLexer(CharStreams.fromString(sql));
        lexer.removeErrorListeners();
        CommonTokenStream tokens = new CommonTokenStream(lexer);
        SqlBaseParser parser = new SqlBaseParser(tokens);
        parser.removeErrorListeners();
        parser.setErrorHandler(new BailErrorStrategy());
        parser.getInterpreter().setPredictionMode(PredictionMode.SLL);
        try {
            return parser.singleStatement();
        } catch (ParseCancellationException retried) {
            // SLL may refuse what LL reads, so only LL's answer counts.
            tokens.seek(0);
            parser.reset();
            parser.getInterpreter().setPredictionMode(PredictionMode.LL);
            return parser.singleStatement();
        }
    }

    private void write(ParserRuleContext node) {
        if (node instanceof CastContext cast) {
            writeCast(cast);
        } else {
            writeWithin(node, start(node), end(node));
        }
    }

    /** The text from {@code from} to {@code to}, which {@code node} covers, with each node inside it written anew. */
    private void writeWithin(ParserRuleContext node, int from, int to) {
        int written = from;
        for (int i = 0; i < node.getChildCount(); i++) {
            ParseTree child = node.getChild(i);
            if (child instanceof ParserRuleContext rule && end(rule) > start(rule)) {
                out.append(sql, written, start(rule));
                write(rule);
                written = end(rule);
            }
        }
        out.append(sql, written, to);
    }

    private void writeCast(CastContext cast) {
        out.append(sql, start(cast), start(cast.expression()));
        write(cast.expression());
        out.append(sql, end(cast.expression()), start(cast.type())).append(type(cast.type()));
        out.append(sql, end(cast.type()), end(cast));
    }

    private String type(TypeContext type) {
        return switch (type) {
            case LegacyArrayTypeContext array -> type(array.type()) + "[]";
            case ArrayTypeContext array -> type(array.type()) + "[]";
            case LegacyMapTypeContext map -> map(map.keyType, map.valueType);
            case RowTypeContext row -> row(row.rowField());
            // DuckDB's types with a time zone take no precision.
            case DateTimeTypeContext time when time.WITH() != null -> time.base.getText() + " "
                    + sql.substring(index(time.WITH().getSymbol().getStartIndex()), end(time));
            case GenericTypeContext generic -> generic(generic);
            default -> text(type);
        };
    }

    private String generic(GenericTypeContext generic) {
        List<TypeContext> types = generic.typeParameter().stream().map(SqlBaseParser.TypeParameterContext::type).toList();
        boolean ofTypes = !types.contains(null);
        String name = generic.identifier().getText().toUpperCase(Locale.ROOT);
        if (ofTypes && name.equals("ARRAY") && types.size() == 1) {
            return type(types.getFirst()) + "[]";
        }
        if (ofTypes && name.equals("MAP") && types.size() == 2) {
            return map(types.get(0), types.get(1));
        }
        return text(generic);
    }

    private String map(TypeContext key, TypeContext value) {
        return "MAP(" + type(key) + ", " + type(value) + ")";
    }

    private String row(List<RowFieldContext> fields) {
        StringBuilder struct = new StringBuilder("STRUCT(");
        for (int i = 0; i < fields.size(); i++) {
            RowFieldContext field = fields.get(i);
            struct.append(i == 0 ? "" : ", ")
                    .append(field.identifier() == null ? "field" + i : text(field.identifier()))
                    .append(' ').append(type(field.type()));
        }
        return struct.append(')').toString();
    }

    private String text(ParserRuleContext node) {
        return sql.substring(start(node), end(node));
    }

    private int start(ParserRuleContext node) {
        return index(node.getStart().getStartIndex());
    }

    /** Just past the last character of {@code node}; its start or before for a rule that matched nothing. */
    private int end(ParserRuleContext node) {
        return node.getStop() == null ? start(node) : index(node.getStop().getStopIndex() + 1);
    }

    /** ANTLR counts code points, where a string counts two chars for one past the basic plane. */
    private int index(int codePoint) {
        return supplementary ? sql.offsetByCodePoints(0, codePoint) : codePoint;
    }
}
