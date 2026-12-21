package io.floci.aws.services.athena;

import io.trino.grammar.sql.SqlBaseParser.AliasedExpressionContext;
import io.trino.grammar.sql.SqlBaseParser.AliasedRelationContext;
import io.trino.grammar.sql.SqlBaseParser.ArithmeticBinaryContext;
import io.trino.grammar.sql.SqlBaseParser.ArithmeticUnaryContext;
import io.trino.grammar.sql.SqlBaseParser.AtTimeZoneContext;
import io.trino.grammar.sql.SqlBaseParser.BetweenContext;
import io.trino.grammar.sql.SqlBaseParser.CastContext;
import io.trino.grammar.sql.SqlBaseParser.ColumnAliasesContext;
import io.trino.grammar.sql.SqlBaseParser.ColumnReferenceContext;
import io.trino.grammar.sql.SqlBaseParser.ComparisonContext;
import io.trino.grammar.sql.SqlBaseParser.DereferenceContext;
import io.trino.grammar.sql.SqlBaseParser.DistinctFromContext;
import io.trino.grammar.sql.SqlBaseParser.ExpressionContext;
import io.trino.grammar.sql.SqlBaseParser.ExtractContext;
import io.trino.grammar.sql.SqlBaseParser.FunctionCallContext;
import io.trino.grammar.sql.SqlBaseParser.GroupByContext;
import io.trino.grammar.sql.SqlBaseParser.IdentifierContext;
import io.trino.grammar.sql.SqlBaseParser.InListContext;
import io.trino.grammar.sql.SqlBaseParser.InSubqueryContext;
import io.trino.grammar.sql.SqlBaseParser.InlineTableContext;
import io.trino.grammar.sql.SqlBaseParser.IntervalLiteralContext;
import io.trino.grammar.sql.SqlBaseParser.IntervalValueExpressionContext;
import io.trino.grammar.sql.SqlBaseParser.JoinRelationContext;
import io.trino.grammar.sql.SqlBaseParser.LambdaContext;
import io.trino.grammar.sql.SqlBaseParser.LateralContext;
import io.trino.grammar.sql.SqlBaseParser.NamedQueryContext;
import io.trino.grammar.sql.SqlBaseParser.NullPredicateContext;
import io.trino.grammar.sql.SqlBaseParser.ParenthesizedExpressionContext;
import io.trino.grammar.sql.SqlBaseParser.ParenthesizedRelationContext;
import io.trino.grammar.sql.SqlBaseParser.PatternRecognitionContext;
import io.trino.grammar.sql.SqlBaseParser.PivotContext;
import io.trino.grammar.sql.SqlBaseParser.PositionalArgumentContext;
import io.trino.grammar.sql.SqlBaseParser.PredicatedContext;
import io.trino.grammar.sql.SqlBaseParser.QuantifiedComparisonContext;
import io.trino.grammar.sql.SqlBaseParser.QueryContext;
import io.trino.grammar.sql.SqlBaseParser.QueryNoWithContext;
import io.trino.grammar.sql.SqlBaseParser.QueryPrimaryDefaultContext;
import io.trino.grammar.sql.SqlBaseParser.QuerySpecificationContext;
import io.trino.grammar.sql.SqlBaseParser.QueryTermContext;
import io.trino.grammar.sql.SqlBaseParser.QueryTermDefaultContext;
import io.trino.grammar.sql.SqlBaseParser.RelationContext;
import io.trino.grammar.sql.SqlBaseParser.RelationDefaultContext;
import io.trino.grammar.sql.SqlBaseParser.RelationPrimaryContext;
import io.trino.grammar.sql.SqlBaseParser.RowConstructorContext;
import io.trino.grammar.sql.SqlBaseParser.SearchedCaseContext;
import io.trino.grammar.sql.SqlBaseParser.SearchedWhenClauseContext;
import io.trino.grammar.sql.SqlBaseParser.SelectAllContext;
import io.trino.grammar.sql.SqlBaseParser.SelectItemContext;
import io.trino.grammar.sql.SqlBaseParser.SelectSingleContext;
import io.trino.grammar.sql.SqlBaseParser.SetOperationContext;
import io.trino.grammar.sql.SqlBaseParser.SimpleCaseContext;
import io.trino.grammar.sql.SqlBaseParser.SimpleWhenClauseContext;
import io.trino.grammar.sql.SqlBaseParser.SortItemContext;
import io.trino.grammar.sql.SqlBaseParser.StatementContext;
import io.trino.grammar.sql.SqlBaseParser.SubqueryContext;
import io.trino.grammar.sql.SqlBaseParser.SubqueryExpressionContext;
import io.trino.grammar.sql.SqlBaseParser.SubqueryRelationContext;
import io.trino.grammar.sql.SqlBaseParser.TableNameContext;
import io.trino.grammar.sql.SqlBaseParser.TimeZoneStringContext;
import io.trino.grammar.sql.SqlBaseParser.TypeConstructorContext;
import io.trino.grammar.sql.SqlBaseParser.WindowSpecificationContext;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.misc.ParseCancellationException;
import org.antlr.v4.runtime.tree.ParseTree;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Writes a query whose {@code timestamp with time zone} values carry their zone one by one, as Trino's do. DuckDB's
 * type is an instant alone, so such a value travels as a struct of its instant {@code i} and its zone {@code z},
 * and every place that reads one is written for it: a comparison or a sort takes the instant, {@code hour} the wall
 * time in the zone.
 *
 * <p>Whether an expression gives such a struct is decided here, by the type each expression, column, CTE and
 * subquery has. The one rule everything rests on is that {@link Type#ZONED} means a struct and any other type means
 * none, so a type that is not known (a table's column, a function without a rule) is {@link Type#OTHER} and still
 * right. A struct that would reach a construct without a rule here makes the whole statement one for the text
 * rewrites of {@link TrinoSqlCompatibility}, never a wrong answer.
 */
final class TrinoZonedTranslator {

    /** What is known of an expression's type; {@code OTHER} for everything that needs no distinction. */
    enum Type { ZONED, INTERVAL, TIMESTAMP, OTHER }

    private record Typed(String sql, Type type) {
    }

    /** A column by its name in lower case, null for one without. */
    private record Column(String name, Type type) {
    }

    /** What a FROM clause names; {@code open} when it can have columns that are not listed, none of them zoned. */
    private record Source(String alias, List<Column> columns, boolean open) {
    }

    private record Scope(Scope parent, List<Source> sources, Map<String, Source> ctes) {
        Scope inner(List<Source> own) {
            return new Scope(this, own, ctes);
        }
    }

    /** A query with its columns, written once it is known which of them have to be zoned whatever they are. */
    private record Written(List<Column> columns, boolean open, Scope scope, Function<BitSet, String> writer) {
        String sql() {
            return writer.apply(new BitSet());
        }

        boolean zoned() {
            return columns.stream().anyMatch(column -> column.type() == Type.ZONED);
        }
    }

    /** A zoned value in a place that has no rule for it. */
    private static final class UnsupportedZonedValue extends RuntimeException {
        private UnsupportedZonedValue(ParserRuleContext place) {
            super(place.getClass().getSimpleName(), null, false, false);
        }
    }

    /** The fields a zone changes, by the name Trino has for each, and DuckDB's name for it. */
    private static final Map<String, String> FIELDS = Map.ofEntries(Map.entry("year", "year"),
            Map.entry("quarter", "quarter"), Map.entry("month", "month"), Map.entry("week", "week"),
            Map.entry("week_of_year", "week"), Map.entry("day", "day"), Map.entry("day_of_month", "day"),
            Map.entry("day_of_week", "isodow"), Map.entry("dow", "isodow"), Map.entry("day_of_year", "doy"),
            Map.entry("doy", "doy"), Map.entry("hour", "hour"), Map.entry("minute", "minute"),
            Map.entry("second", "second"), Map.entry("timezone_hour", "timezone_hour"),
            Map.entry("timezone_minute", "timezone_minute"));

    private final SqlText text;
    private boolean zonedValues;

    private TrinoZonedTranslator(String sql) {
        this.text = new SqlText(sql);
    }

    /**
     * {@code sql} with its zoned values as structs, or empty when it has none, when Trino's grammar does not read it
     * or when one of them stands where this class has no rule for it.
     */
    static Optional<String> translate(String sql) {
        try {
            StatementContext statement = SqlText.parse(sql).getRuleContext(StatementContext.class, 0);
            ParserRuleContext query = statement;
            while (!(query instanceof QueryContext) && query.getChildCount() == 1
                    && query.getChild(0) instanceof ParserRuleContext only) {
                query = only;
            }
            if (!(query instanceof QueryContext root)) {
                return Optional.empty();
            }
            TrinoZonedTranslator translator = new TrinoZonedTranslator(sql);
            String written = translator.query(root, new Scope(null, List.of(), Map.of())).sql();
            return translator.zonedValues
                    ? Optional.of(sql.substring(0, translator.text.start(root)) + written
                            + sql.substring(translator.text.end(root)))
                    : Optional.empty();
        } catch (ParseCancellationException | UnsupportedZonedValue | StackOverflowError leftAsWritten) {
            // The text rewrites serve the statement, as they did before there was a tree to read.
            return Optional.empty();
        }
    }

    // Queries

    private Written query(QueryContext query, Scope parent) {
        if (query.with() == null) {
            return queryNoWith(query.queryNoWith(), parent);
        }
        Map<String, Source> ctes = new HashMap<>(parent.ctes());
        Scope scope = new Scope(parent.parent(), parent.sources(), ctes);
        StringBuilder with = new StringBuilder(query.with().RECURSIVE() == null ? "WITH " : "WITH RECURSIVE ");
        boolean first = true;
        for (NamedQueryContext named : query.with().namedQuery()) {
            String name = name(named.name);
            if (query.with().RECURSIVE() != null) {
                // The name stands for a table inside its own query, which no type is known for yet.
                ctes.put(name, new Source(name, List.of(), true));
            }
            Written written = query(named.query(), scope);
            if (query.with().RECURSIVE() != null && written.zoned()) {
                throw new UnsupportedZonedValue(named);
            }
            ctes.put(name, source(name, named.columnAliases(), written.columns(), written.open()));
            with.append(first ? "" : ", ").append(text.of(named.name))
                    .append(named.columnAliases() == null ? "" : " " + text.of(named.columnAliases()))
                    .append(" AS (").append(written.sql()).append(')');
            first = false;
        }
        Written body = queryNoWith(query.queryNoWith(), scope);
        return new Written(body.columns(), body.open(), body.scope(),
                zoned -> with + " " + body.writer().apply(zoned));
    }

    private Written queryNoWith(QueryNoWithContext query, Scope parent) {
        Written term = queryTerm(query.queryTerm(), parent);
        Map<ParserRuleContext, String> sorts = new LinkedHashMap<>();
        if (query.orderBy() != null) {
            for (SortItemContext item : query.orderBy().sortItem()) {
                sorts.put(item, sortItem(item, term.columns(), term.scope()));
            }
        }
        return new Written(term.columns(), term.open(), term.scope(), zoned -> {
            Map<ParserRuleContext, String> parts = new LinkedHashMap<>(sorts);
            parts.put(query.queryTerm(), term.writer().apply(zoned));
            return text.with(query, parts);
        });
    }

    /**
     * A sort by an output column stays as it is: DuckDB sorts a struct by its first field, the instant, and does not
     * take an expression over a column of a UNION there.
     */
    private String sortItem(SortItemContext item, List<Column> output, Scope scope) {
        String name = columnName(item.expression());
        if (name != null && output.stream().anyMatch(column -> name.equals(column.name()))) {
            return text.of(item);
        }
        return text.with(item, Map.of(item.expression(), instant(typed(item.expression(), scope))));
    }

    private Written queryTerm(QueryTermContext term, Scope parent) {
        return switch (term) {
            case QueryTermDefaultContext only -> switch (only.queryPrimary()) {
                case QueryPrimaryDefaultContext specification -> querySpecification(specification.querySpecification(), parent);
                case InlineTableContext values -> values(values, parent);
                case SubqueryContext subquery -> {
                    Written inner = queryNoWith(subquery.queryNoWith(), parent);
                    yield new Written(inner.columns(), inner.open(), parent,
                            zoned -> "(" + inner.writer().apply(zoned) + ")");
                }
                default -> new Written(List.of(), true, parent, zoned -> {
                    refuse(!zoned.isEmpty(), only);
                    return text.of(only);
                });
            };
            case SetOperationContext operation -> setOperation(operation, parent);
            default -> throw new UnsupportedZonedValue(term);
        };
    }

    private Written setOperation(SetOperationContext operation, Scope parent) {
        Written left = queryTerm(operation.left, parent);
        Written right = queryTerm(operation.right, parent);
        boolean zoned = left.zoned() || right.zoned();
        boolean all = operation.UNION() != null && operation.setQuantifier() != null
                && operation.setQuantifier().ALL() != null;
        // Which of two equal instants Trino keeps is not DuckDB's choice, which tells their zones apart.
        refuse(zoned && (!all || operation.corresponding() != null || left.open() || right.open()
                || left.columns().size() != right.columns().size()), operation);
        List<Column> columns = new ArrayList<>();
        for (int i = 0; i < left.columns().size(); i++) {
            Column column = left.columns().get(i);
            columns.add(i < right.columns().size()
                    ? new Column(column.name(), merged(column.type(), right.columns().get(i).type())) : column);
        }
        Scope output = parent.inner(List.of(new Source(null, columns, left.open())));
        return new Written(columns, left.open(), output, wanted -> {
            BitSet each = zonedOf(columns);
            each.or(wanted);
            return text.with(operation, Map.of(operation.left, left.writer().apply(each),
                    operation.right, right.writer().apply(each)));
        });
    }

    private Written values(InlineTableContext values, Scope parent) {
        List<List<Typed>> rows = new ArrayList<>();
        for (ExpressionContext row : values.expression()) {
            rows.add(only(row) instanceof RowConstructorContext constructor && !constructor.expression().isEmpty()
                    ? constructor.expression().stream().map(value -> typed(value, parent)).toList()
                    : List.of(typed(row, parent)));
        }
        List<Column> columns = new ArrayList<>();
        for (int i = 0; i < rows.getFirst().size(); i++) {
            Type type = rows.getFirst().get(i).type();
            for (List<Typed> row : rows) {
                refuse(row.size() != rows.getFirst().size(), values);
                type = merged(type, row.get(i).type());
            }
            columns.add(new Column(null, type));
        }
        return new Written(columns, false, parent, wanted -> {
            BitSet each = zonedOf(columns);
            each.or(wanted);
            return "VALUES " + rows.stream().map(row -> {
                List<String> written = new ArrayList<>();
                for (int i = 0; i < row.size(); i++) {
                    written.add(each.get(i) ? zoned(row.get(i)) : row.get(i).sql());
                }
                return "(" + String.join(", ", written) + ")";
            }).collect(Collectors.joining(", "));
        });
    }

    private Written querySpecification(QuerySpecificationContext query, Scope parent) {
        Map<ParserRuleContext, String> parts = new LinkedHashMap<>();
        List<Source> sources = new ArrayList<>();
        for (RelationContext relation : query.relation()) {
            parts.put(relation, relation(relation, parent, sources));
        }
        Scope scope = parent.inner(sources);
        List<Column> columns = new ArrayList<>();
        Map<SelectSingleContext, Integer> singles = new LinkedHashMap<>();
        Map<SelectSingleContext, Typed> values = new LinkedHashMap<>();
        boolean open = false;
        for (SelectItemContext item : query.selectItem()) {
            if (item instanceof SelectSingleContext single) {
                AliasedExpressionContext aliased = single.aliasedExpression();
                Typed value = typed(aliased.expression(), scope);
                singles.put(single, columns.size());
                values.put(single, value);
                columns.add(new Column(aliased.identifier() != null
                        ? name(aliased.identifier()) : columnName(aliased.expression()), value.type()));
            } else {
                SelectAllContext all = (SelectAllContext) item;
                refuse(all.columnAliases() != null, all);
                String of = all.primaryExpression() == null ? null : columnName(all.primaryExpression());
                for (Source source : sources) {
                    if (of == null || of.equals(source.alias())) {
                        columns.addAll(source.columns());
                        open |= source.open();
                    }
                }
            }
        }
        boolean zonedOutput = columns.stream().anyMatch(column -> column.type() == Type.ZONED);
        refuse(zonedOutput && query.setQuantifier() != null && query.setQuantifier().DISTINCT() != null, query);
        if (query.where != null) {
            parts.put(query.where, typed(query.where, scope).sql());
        }
        if (query.having != null) {
            parts.put(query.having, typed(query.having, scope).sql());
        }
        query.windowDefinition().forEach(window ->
                parts.put(window.windowSpecification(), window(window.windowSpecification(), scope)));
        if (query.groupBy() != null) {
            parts.put(query.groupBy(), groupBy(query.groupBy(), columns, scope));
        }
        boolean anyOpen = open;
        return new Written(columns, open, scope, wanted -> {
            refuse(anyOpen && !wanted.isEmpty(), query);
            BitSet left = (BitSet) wanted.clone();
            left.andNot(zonedOf(columns));
            Map<ParserRuleContext, String> written = new LinkedHashMap<>(parts);
            singles.forEach((single, i) -> {
                Typed value = values.get(single);
                AliasedExpressionContext aliased = single.aliasedExpression();
                String sql = left.get(i) ? zoned(value) : value.sql();
                left.clear(i);
                boolean rewritten = aliased.identifier() == null && !sql.equals(text.of(aliased.expression()));
                String own = columnName(aliased.expression());
                written.put(aliased.expression(), !rewritten ? sql
                        : sql + " AS \"" + (own == null ? "_col" + i : own) + "\"");
            });
            refuse(!left.isEmpty(), query);
            return text.with(query, written);
        });
    }

    /** Trino groups by the instant and shows one row's zone, which takes an aggregate in the select list. */
    private String groupBy(GroupByContext groupBy, List<Column> columns, Scope scope) {
        for (ParserRuleContext key : text.outermost(groupBy, ExpressionContext.class)) {
            String written = text.of(key);
            boolean ordinal = written.chars().allMatch(Character::isDigit);
            int at = ordinal ? Integer.parseInt(written) - 1 : -1;
            refuse(at >= 0 && at < columns.size() && columns.get(at).type() == Type.ZONED, key);
        }
        return plain(groupBy, scope);
    }

    // Relations

    /** {@code relation} written, with what it names added to {@code sources}, which a lateral one can read. */
    private String relation(ParserRuleContext relation, Scope parent, List<Source> sources) {
        return switch (relation) {
            case JoinRelationContext join -> {
                Map<ParserRuleContext, String> parts = new LinkedHashMap<>();
                int before = sources.size();
                parts.put(join.left, relation(join.left, parent, sources));
                ParserRuleContext right = join.right != null ? join.right : join.rightRelation;
                parts.put(right, relation(right, parent, sources));
                List<Source> joined = sources.subList(before, sources.size());
                boolean byName = join.NATURAL() != null
                        || join.joinCriteria() != null && join.joinCriteria().USING() != null;
                refuse(byName && joined.stream().flatMap(source -> source.columns().stream())
                        .anyMatch(column -> column.type() == Type.ZONED), join);
                if (join.joinCriteria() != null && join.joinCriteria().ON() != null) {
                    ParserRuleContext on = join.joinCriteria().booleanExpression();
                    parts.put(join.joinCriteria(), text.with(join.joinCriteria(),
                            Map.of(on, typed(on, parent.inner(sources)).sql())));
                }
                yield text.with(join, parts);
            }
            case AliasedRelationContext aliased -> {
                List<Source> inner = new ArrayList<>();
                String written = relationPrimary(aliased.relationPrimary(), parent, sources, inner);
                if (aliased.identifier() == null) {
                    sources.addAll(inner);
                } else {
                    List<Column> columns = inner.stream().flatMap(source -> source.columns().stream()).toList();
                    sources.add(source(name(aliased.identifier()), aliased.columnAliases(), columns,
                            inner.stream().anyMatch(Source::open)));
                }
                yield text.with(aliased, Map.of(aliased.relationPrimary(), written));
            }
            case PivotContext pivot when pivot.PIVOT() != null -> throw new UnsupportedZonedValue(pivot);
            case PatternRecognitionContext pattern when pattern.MATCH_RECOGNIZE() != null ->
                    throw new UnsupportedZonedValue(pattern);
            case RelationDefaultContext only -> relation(only.sampledRelation(), parent, sources);
            default -> {
                ParserRuleContext inner = (ParserRuleContext) relation.getChild(0);
                yield text.with(relation, Map.of(inner, relation(inner, parent, sources)));
            }
        };
    }

    private String relationPrimary(RelationPrimaryContext primary, Scope parent, List<Source> before, List<Source> own) {
        switch (primary) {
            case TableNameContext table -> {
                List<IdentifierContext> parts = table.qualifiedName().identifier();
                String name = name(parts.getLast());
                Source cte = parts.size() == 1 ? parent.ctes().get(name) : null;
                own.add(cte != null ? cte : new Source(name, List.of(), true));
                return text.of(table);
            }
            case SubqueryRelationContext subquery -> {
                Written written = query(subquery.query(), parent);
                own.add(new Source(null, written.columns(), written.open()));
                return "(" + written.sql() + ")";
            }
            case LateralContext lateral -> {
                Written written = query(lateral.query(), parent.inner(List.copyOf(before)));
                own.add(new Source(null, written.columns(), written.open()));
                return "LATERAL (" + written.sql() + ")";
            }
            case ParenthesizedRelationContext parenthesized -> {
                return "(" + relation(parenthesized.relation(), parent, own) + ")";
            }
            default -> {
                own.add(new Source(null, List.of(), true));
                return typed(primary, parent.inner(List.copyOf(before))).sql();
            }
        }
    }

    private Source source(String alias, ColumnAliasesContext names, List<Column> columns, boolean open) {
        if (names == null) {
            return new Source(alias, columns, open);
        }
        List<Column> named = new ArrayList<>();
        for (int i = 0; i < names.identifier().size(); i++) {
            named.add(new Column(name(names.identifier(i)), i < columns.size() ? columns.get(i).type() : Type.OTHER));
        }
        // Behind a star over a table the position of a listed column is not known.
        refuse(open && columns.stream().anyMatch(column -> column.type() == Type.ZONED), names);
        return new Source(alias, named, false);
    }

    // Expressions

    private Typed typed(ParserRuleContext node, Scope scope) {
        return switch (node) {
            case QueryContext query -> {
                Written written = query(query, scope);
                refuse(written.columns().size() > 1 && written.zoned(), query);
                yield new Typed(written.sql(), written.columns().size() == 1
                        ? written.columns().getFirst().type() : Type.OTHER);
            }
            case ColumnReferenceContext column -> column(column, null, name(column.identifier()), scope);
            case DereferenceContext field when columnName(field.base) != null ->
                    column(field, columnName(field.base), name(field.fieldName), scope);
            case SubqueryExpressionContext subquery -> {
                Typed inner = typed(subquery.query(), scope);
                yield new Typed("(" + inner.sql() + ")", inner.type());
            }
            case ParenthesizedExpressionContext parenthesized -> {
                Typed inner = typed(parenthesized.expression(), scope);
                yield new Typed("(" + inner.sql() + ")", inner.type());
            }
            case IntervalLiteralContext interval -> new Typed(text.of(interval), Type.INTERVAL);
            case IntervalValueExpressionContext interval ->
                    new Typed(children(interval, scope), Type.INTERVAL);
            case TypeConstructorContext literal -> new Typed(text.of(literal), literal.identifier() != null
                    && name(literal.identifier()).equals("timestamp") ? Type.TIMESTAMP : Type.OTHER);
            case AtTimeZoneContext at when at.timeZoneSpecifier() instanceof TimeZoneStringContext zone ->
                    zonedValue("floci_zoned_at(" + instant(typed(at.valueExpression(), scope)) + ", "
                            + zoneName(text.of(zone.string())) + ")");
            case ArithmeticUnaryContext unary -> {
                Typed value = typed(unary.valueExpression(), scope);
                refuse(value.type() == Type.ZONED, unary);
                yield new Typed(text.with(unary, Map.of(unary.valueExpression(), value.sql())), value.type());
            }
            case ArithmeticBinaryContext arithmetic -> arithmetic(arithmetic, scope);
            case PredicatedContext predicated when predicated.predicate() != null -> predicated(predicated, scope);
            case CastContext cast -> cast(cast, scope);
            case ExtractContext extract -> {
                Typed value = typed(extract.valueExpression(), scope);
                yield value.type() == Type.ZONED
                        ? field(name(extract.identifier()), value, extract)
                        : new Typed(text.with(extract, Map.of(extract.valueExpression(), value.sql())), Type.OTHER);
            }
            case SimpleCaseContext simple -> simpleCase(simple, scope);
            case SearchedCaseContext searched -> searchedCase(searched, scope);
            case LambdaContext lambda -> new Typed(text.with(lambda, Map.of(lambda.expression(),
                    plain(lambda.expression(), scope.inner(List.of(new Source(null, lambda.identifier().stream()
                            .map(parameter -> new Column(name(parameter), Type.OTHER)).toList(), false)))))), Type.OTHER);
            case WindowSpecificationContext window -> new Typed(window(window, scope), Type.OTHER);
            case FunctionCallContext call -> call(call, scope);
            case ParserRuleContext only when only.getChildCount() == 1
                    && only.getChild(0) instanceof ParserRuleContext child -> typed(child, scope);
            default -> new Typed(children(node, scope), Type.OTHER);
        };
    }

    /** {@code node} with its parts written, none of which can be zoned: nothing here knows what it does with one. */
    private String children(ParserRuleContext node, Scope scope) {
        Map<ParserRuleContext, String> parts = new LinkedHashMap<>();
        for (int i = 0; i < node.getChildCount(); i++) {
            if (node.getChild(i) instanceof ParserRuleContext child && text.end(child) > text.start(child)) {
                parts.put(child, plain(child, scope));
            }
        }
        return text.with(node, parts);
    }

    private String plain(ParserRuleContext node, Scope scope) {
        Typed value = typed(node, scope);
        refuse(value.type() == Type.ZONED, node);
        return value.sql();
    }

    private Typed column(ParserRuleContext node, String qualifier, String name, Scope scope) {
        boolean uncertain = false;
        for (Scope at = scope; at != null; at = at.parent()) {
            List<Type> found = at.sources().stream()
                    .filter(source -> qualifier == null || qualifier.equals(source.alias()))
                    .flatMap(source -> source.columns().stream())
                    .filter(column -> name.equals(column.name())).map(Column::type).distinct().toList();
            if (!found.isEmpty()) {
                refuse(found.contains(Type.ZONED) && (uncertain || found.size() > 1), node);
                return new Typed(text.of(node), found.size() == 1 ? found.getFirst() : Type.OTHER);
            }
            // The name can be a column of a table here, which hides an outer one.
            uncertain |= at.sources().stream()
                    .anyMatch(source -> source.open() && (qualifier == null || qualifier.equals(source.alias())));
        }
        return new Typed(text.of(node), Type.OTHER);
    }

    private Typed arithmetic(ArithmeticBinaryContext node, Scope scope) {
        Typed left = typed(node.left, scope);
        Typed right = typed(node.right, scope);
        boolean minus = node.MINUS() != null;
        boolean sum = minus || node.PLUS() != null;
        if (left.type() == Type.ZONED || right.type() == Type.ZONED) {
            refuse(!sum, node);
            if (!minus) {
                refuse(left.type() == right.type(), node);
                return left.type() == Type.ZONED ? added(left, interval(right)) : added(right, interval(left));
            }
            if (left.type() == Type.ZONED && right.type() == Type.INTERVAL) {
                return added(left, "-(" + right.sql() + ")");
            }
            // A value of an unknown type can be an interval as well as a time.
            refuse(left.type() == Type.OTHER || right.type() == Type.OTHER, node);
            return new Typed("(" + instant(left) + " - " + instant(right) + ")", Type.INTERVAL);
        }
        Type type = Type.OTHER;
        if (sum && left.type() == Type.TIMESTAMP && right.type() == Type.TIMESTAMP) {
            type = Type.INTERVAL;
        } else if (sum && (left.type() == Type.TIMESTAMP || right.type() == Type.TIMESTAMP)) {
            type = Type.TIMESTAMP;
        } else if (sum ? left.type() == Type.INTERVAL && right.type() == Type.INTERVAL
                : left.type() == Type.INTERVAL || right.type() == Type.INTERVAL) {
            type = Type.INTERVAL;
        }
        return new Typed(text.with(node, Map.of(node.left, left.sql(), node.right, right.sql())), type);
    }

    /** An operand of an unknown type can only be an interval there, and an untyped NULL has to say so. */
    private static String interval(Typed value) {
        return value.type() == Type.INTERVAL ? value.sql() : "CAST(" + value.sql() + " AS INTERVAL)";
    }

    private Typed added(Typed value, String interval) {
        return zonedValue("floci_zoned_add(" + value.sql() + ", " + interval + ")");
    }

    private Typed predicated(PredicatedContext node, Scope scope) {
        ParserRuleContext predicate = node.predicate();
        Typed value = typed(node.valueExpression(), scope);
        Map<ParserRuleContext, Typed> operands = new LinkedHashMap<>();
        QueryContext subquery = null;
        switch (predicate) {
            case ComparisonContext comparison -> operands.put(comparison.right, typed(comparison.right, scope));
            case DistinctFromContext distinct -> operands.put(distinct.right, typed(distinct.right, scope));
            case BetweenContext between -> {
                operands.put(between.lower, typed(between.lower, scope));
                operands.put(between.upper, typed(between.upper, scope));
            }
            case InListContext in -> in.expression().forEach(item -> operands.put(item, typed(item, scope)));
            case InSubqueryContext in -> subquery = in.query();
            case QuantifiedComparisonContext quantified -> subquery = quantified.query();
            case NullPredicateContext ignored -> {
                return new Typed(text.with(node, Map.of(node.valueExpression(), value.sql())), Type.OTHER);
            }
            default -> {
                return new Typed(text.with(node, Map.of(node.valueExpression(), plain(node.valueExpression(), scope),
                        predicate, children(predicate, scope))), Type.OTHER);
            }
        }
        Map<ParserRuleContext, String> parts = new LinkedHashMap<>();
        operands.forEach((operand, typed) -> parts.put(operand, instant(typed)));
        if (subquery != null) {
            Typed rows = typed(subquery, scope);
            parts.put(subquery, rows.type() != Type.ZONED ? rows.sql()
                    : "SELECT struct_extract(floci_q.v, 'i') FROM (" + rows.sql() + ") AS floci_q(v)");
        }
        return new Typed(text.with(node, Map.of(node.valueExpression(), instant(value),
                predicate, text.with(predicate, parts))), Type.OTHER);
    }

    private Typed cast(CastContext node, Scope scope) {
        Typed value = typed(node.expression(), scope);
        String type = text.of(node.type()).toLowerCase(Locale.ROOT).replaceAll("\\(.*?\\)|\\s+", " ").strip()
                .replaceAll(" +", " ");
        if (value.type() == Type.ZONED) {
            boolean length = text.of(node.type()).indexOf('(') >= 0;
            return switch (type) {
                case "timestamp with time zone" -> value;
                case "varchar" -> {
                    refuse(length, node);
                    yield new Typed("floci_zoned_text(" + value.sql() + ")", Type.OTHER);
                }
                case "date" -> new Typed("floci_zoned_date(" + value.sql() + ")", Type.OTHER);
                case "timestamp" -> new Typed("CAST(" + instant(value) + " AS TIMESTAMP)", Type.TIMESTAMP);
                default -> throw new UnsupportedZonedValue(node);
            };
        }
        return new Typed(text.with(node, Map.of(node.expression(), value.sql())), switch (type) {
            case "timestamp", "timestamp without time zone" -> Type.TIMESTAMP;
            case String interval when interval.startsWith("interval") -> Type.INTERVAL;
            default -> Type.OTHER;
        });
    }

    private Typed simpleCase(SimpleCaseContext node, Scope scope) {
        Map<ParserRuleContext, String> parts = new LinkedHashMap<>();
        parts.put(node.operand, instant(typed(node.operand, scope)));
        Map<ParserRuleContext, Typed> results = new LinkedHashMap<>();
        for (SimpleWhenClauseContext when : node.simpleWhenClause()) {
            parts.put(when.condition, instant(typed(when.condition, scope)));
            results.put(when.result, typed(when.result, scope));
        }
        return caseOf(node, node.elseExpression, parts, results, scope);
    }

    private Typed searchedCase(SearchedCaseContext node, Scope scope) {
        Map<ParserRuleContext, String> parts = new LinkedHashMap<>();
        Map<ParserRuleContext, Typed> results = new LinkedHashMap<>();
        for (SearchedWhenClauseContext when : node.searchedWhenClause()) {
            parts.put(when.condition, typed(when.condition, scope).sql());
            results.put(when.result, typed(when.result, scope));
        }
        return caseOf(node, node.elseExpression, parts, results, scope);
    }

    private Typed caseOf(ParserRuleContext node, ExpressionContext otherwise, Map<ParserRuleContext, String> parts,
                         Map<ParserRuleContext, Typed> results, Scope scope) {
        if (otherwise != null) {
            results.put(otherwise, typed(otherwise, scope));
        }
        Type type = merged(results.values());
        results.forEach((result, value) -> parts.put(result, type == Type.ZONED ? zoned(value) : value.sql()));
        return new Typed(text.with(node, parts), type);
    }

    private String window(WindowSpecificationContext window, Scope scope) {
        Map<ParserRuleContext, String> parts = new LinkedHashMap<>();
        for (ExpressionContext partition : window.partition) {
            parts.put(partition, instant(typed(partition, scope)));
        }
        if (window.orderBy() != null) {
            Map<ParserRuleContext, String> sorts = new LinkedHashMap<>();
            window.orderBy().sortItem().forEach(item -> sorts.put(item, sortItem(item, List.of(), scope)));
            parts.put(window.orderBy(), text.with(window.orderBy(), sorts));
        }
        return text.with(window, parts);
    }

    // Functions

    private Typed call(FunctionCallContext call, Scope scope) {
        String function = call.qualifiedName().getText().toLowerCase(Locale.ROOT);
        if (call.argument().stream().anyMatch(argument -> !(argument instanceof PositionalArgumentContext))) {
            return new Typed(children(call, scope), Type.OTHER);
        }
        List<ExpressionContext> given = call.argument().stream()
                .map(argument -> ((PositionalArgumentContext) argument).expression()).toList();
        List<Typed> arguments = given.stream().map(argument -> typed(argument, scope)).toList();
        boolean anyZoned = arguments.stream().anyMatch(argument -> argument.type() == Type.ZONED);
        int count = arguments.size();
        if (function.equals("with_timezone") && count == 2) {
            refuse(anyZoned, call);
            return zonedValue("floci_zoned_with(" + arguments.get(0).sql() + ", " + zoneName(arguments.get(1).sql()) + ")");
        }
        if (function.equals("at_timezone") && count == 2) {
            refuse(arguments.get(1).type() == Type.ZONED, call);
            return zonedValue("floci_zoned_at(" + instant(arguments.get(0)) + ", "
                    + zoneName(arguments.get(1).sql()) + ")");
        }
        if (function.equals("from_iso8601_timestamp") && count == 1) {
            return zonedValue("floci_zoned_iso(" + arguments.getFirst().sql() + ")");
        }
        List<String> written = arguments.stream().map(Typed::sql).toList();
        if (!anyZoned) {
            return new Typed(rewritten(call, given, written, null, scope),
                    switch (function) {
                        case "coalesce", "greatest", "least" -> merged(arguments);
                        case "if" -> merged(arguments.subList(1, count));
                        case "nullif", "max", "min", "lag", "lead", "first_value", "last_value" -> arguments.getFirst().type();
                        default -> Type.OTHER;
                    });
        }
        Typed first = arguments.getFirst();
        List<String> all = arguments.stream().map(TrinoZonedTranslator::zoned).toList();
        return switch (function) {
            case "coalesce" -> new Typed("coalesce(" + String.join(", ", all) + ")", Type.ZONED);
            case "greatest", "least" -> new Typed("floci_zoned_" + function + "([" + String.join(", ", all) + "])", Type.ZONED);
            case "nullif" -> first.type() != Type.ZONED
                    ? new Typed("nullif(" + first.sql() + ", " + instant(arguments.get(1)) + ")", first.type())
                    : new Typed("floci_zoned_nullif(" + String.join(", ", all) + ")", Type.ZONED);
            case "if" -> {
                refuse(first.type() == Type.ZONED, call);
                yield new Typed("CASE WHEN " + first.sql() + " THEN " + all.get(1)
                        + (count > 2 ? " ELSE " + all.get(2) : "") + " END", Type.ZONED);
            }
            case "max", "min" -> {
                refuse(count != 1, call);
                yield new Typed(rewritten(call, given, List.of(first.sql() + ", " + instant(first)),
                        function.equals("max") ? "arg_max" : "arg_min", scope), Type.ZONED);
            }
            case "max_by", "min_by" -> {
                refuse(count != 2, call);
                yield new Typed(rewritten(call, given, List.of(first.sql(), instant(arguments.get(1))), null, scope),
                        first.type());
            }
            case "first_value", "last_value", "nth_value", "any_value", "arbitrary" ->
                    new Typed(rewritten(call, given, written, null, scope), first.type());
            case "lag", "lead" -> {
                List<String> shifted = new ArrayList<>(written);
                if (count == 3) {
                    refuse(first.type() != Type.ZONED, call);
                    shifted.set(2, all.get(2));
                }
                yield new Typed(rewritten(call, given, shifted, null, scope), first.type());
            }
            case "count" -> new Typed(rewritten(call, given, arguments.stream()
                    .map(TrinoZonedTranslator::instant).toList(), null, scope), Type.OTHER);
            case "to_iso8601" -> new Typed("floci_zoned_iso8601(" + first.sql() + ")", Type.OTHER);
            case "to_unixtime" -> new Typed("epoch(" + instant(first) + ")", Type.OTHER);
            case "date" -> new Typed("floci_zoned_date(" + first.sql() + ")", Type.OTHER);
            case "date_trunc" -> {
                refuse(count != 2 || first.type() == Type.ZONED, call);
                yield new Typed("floci_zoned_date_trunc(" + first.sql() + ", " + arguments.get(1).sql() + ")", Type.ZONED);
            }
            case "date_diff" -> {
                refuse(count != 3 || first.type() == Type.ZONED, call);
                yield new Typed("floci_zoned_date_diff(" + first.sql() + ", " + all.get(1) + ", " + all.get(2) + ")",
                        Type.OTHER);
            }
            default -> {
                refuse(count != 1, call);
                yield field(function, first, call);
            }
        };
    }

    /** {@code call} with other arguments, and another name unless that is null; its FILTER and OVER are written too. */
    private String rewritten(FunctionCallContext call, List<ExpressionContext> given, List<String> arguments,
                             String name, Scope scope) {
        Map<ParserRuleContext, String> parts = new LinkedHashMap<>();
        if (name != null) {
            parts.put(call.qualifiedName(), name);
        }
        for (int i = 0; i < given.size(); i++) {
            parts.put(call.argument(i), arguments.get(i));
        }
        for (ParserRuleContext part : new ParserRuleContext[] {call.filter(), call.over(), call.orderBy()}) {
            if (part != null) {
                parts.put(part, plain(part, scope));
            }
        }
        return text.with(call, parts);
    }

    private static Typed field(String name, Typed value, ParserRuleContext place) {
        String part = FIELDS.get(name);
        refuse(part == null, place);
        return new Typed("floci_zoned_part('" + part + "', " + value.sql() + ")", Type.OTHER);
    }

    // Types

    private Typed zonedValue(String sql) {
        zonedValues = true;
        return new Typed(sql, Type.ZONED);
    }

    /** {@code value} as a struct: a value that carries no zone is one in UTC, the zone of an Athena session. */
    private static String zoned(Typed value) {
        return value.type() == Type.ZONED ? value.sql() : "floci_zoned(" + value.sql() + ")";
    }

    private static String instant(Typed value) {
        return value.type() == Type.ZONED ? "struct_extract(" + value.sql() + ", 'i')" : value.sql();
    }

    private static Type merged(Iterable<Typed> values) {
        Type type = null;
        for (Typed value : values) {
            type = type == null ? value.type() : merged(type, value.type());
        }
        return type == null ? Type.OTHER : type;
    }

    private static Type merged(Type one, Type other) {
        if (one == other) {
            return one;
        }
        return one == Type.ZONED || other == Type.ZONED ? Type.ZONED : Type.OTHER;
    }

    private static BitSet zonedOf(List<Column> columns) {
        BitSet zoned = new BitSet();
        for (int i = 0; i < columns.size(); i++) {
            zoned.set(i, columns.get(i).type() == Type.ZONED);
        }
        return zoned;
    }

    private static void refuse(boolean unsupported, ParserRuleContext place) {
        if (unsupported) {
            throw new UnsupportedZonedValue(place);
        }
    }

    // Names

    /** A zone written as a literal, by the name Athena shows it under. */
    private static String zoneName(String sql) {
        boolean literal = sql.length() > 1 && sql.indexOf('\'') == 0 && sql.indexOf('\'', 1) == sql.length() - 1;
        return literal ? "'" + TrinoSqlCompatibility.canonicalZone(sql.substring(1, sql.length() - 1)) + "'" : sql;
    }

    private static String name(IdentifierContext identifier) {
        String name = identifier.getText();
        return (name.startsWith("\"") ? name.substring(1, name.length() - 1).replace("\"\"", "\"") : name)
                .toLowerCase(Locale.ROOT);
    }

    /** The name of the column {@code node} is, without what qualifies it, or null when it is anything else. */
    private static String columnName(ParserRuleContext node) {
        return switch (only(node)) {
            case ColumnReferenceContext column -> name(column.identifier());
            case DereferenceContext field -> name(field.fieldName);
            default -> null;
        };
    }

    /** What {@code node} comes down to through the rules that only stand for the one below them. */
    private static ParserRuleContext only(ParserRuleContext node) {
        ParserRuleContext at = node;
        while (!(at instanceof ColumnReferenceContext) && at.getChildCount() == 1
                && at.getChild(0) instanceof ParserRuleContext child) {
            at = child;
        }
        return at;
    }

    /** The statement's text by the nodes of its tree. */
    private static final class SqlText {
        private final String sql;
        private final boolean supplementary;

        private SqlText(String sql) {
            this.sql = sql;
            this.supplementary = sql.codePointCount(0, sql.length()) != sql.length();
        }

        private static ParserRuleContext parse(String sql) {
            return TrinoCastTranslator.parse(sql);
        }

        private String of(ParserRuleContext node) {
            return sql.substring(start(node), end(node));
        }

        /** The text of {@code node} with each of {@code parts}, nodes anywhere inside it, replaced. */
        private String with(ParserRuleContext node, Map<? extends ParserRuleContext, String> parts) {
            List<ParserRuleContext> ordered = new ArrayList<>(parts.keySet());
            ordered.sort((a, b) -> Integer.compare(start(a), start(b)));
            StringBuilder out = new StringBuilder();
            int written = start(node);
            for (ParserRuleContext part : ordered) {
                out.append(sql, written, start(part)).append(parts.get(part));
                written = end(part);
            }
            return out.append(sql, written, end(node)).toString();
        }

        private List<ParserRuleContext> outermost(ParserRuleContext node, Class<? extends ParserRuleContext> kind) {
            List<ParserRuleContext> found = new ArrayList<>();
            for (int i = 0; i < node.getChildCount(); i++) {
                ParseTree child = node.getChild(i);
                if (kind.isInstance(child)) {
                    found.add((ParserRuleContext) child);
                } else if (child instanceof ParserRuleContext rule) {
                    found.addAll(outermost(rule, kind));
                }
            }
            return found;
        }

        private int start(ParserRuleContext node) {
            return index(node.getStart().getStartIndex());
        }

        private int end(ParserRuleContext node) {
            return node.getStop() == null ? start(node) : index(node.getStop().getStopIndex() + 1);
        }

        private int index(int codePoint) {
            return supplementary ? sql.offsetByCodePoints(0, codePoint) : codePoint;
        }
    }
}
