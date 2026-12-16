package com.cnsportiot.cloud.schema;

import com.cnsportiot.cloud.domain.entity.AcademicTerm;
import com.cnsportiot.cloud.domain.entity.ConversationSummary;
import com.cnsportiot.cloud.domain.entity.HolidayEntry;
import com.cnsportiot.cloud.domain.entity.Lesson;
import com.cnsportiot.cloud.domain.entity.LessonOccurrence;
import com.cnsportiot.cloud.domain.entity.StudentMemory;
import com.cnsportiot.cloud.domain.entity.TokenUsageRecord;
import com.cnsportiot.cloud.domain.entity.TrainingSession;
import com.cnsportiot.cloud.ops.entity.EdgeDevice;
import com.cnsportiot.cloud.ops.entity.EdgeProcessRun;
import com.cnsportiot.cloud.ops.entity.EdgeTelemetryLog;
import com.cnsportiot.cloud.ops.entity.EdgeTelemetryMetric;
import com.cnsportiot.cloud.ops.entity.OpsChatSession;
import org.hibernate.boot.Metadata;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy;
import org.hibernate.boot.registry.StandardServiceRegistry;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.hibernate.mapping.Column;
import org.hibernate.mapping.PersistentClass;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 建表脚本必须覆盖实体映射的每一列。
 *
 * <p>这个仓库没有迁移框架,表是手工建的,于是出过这样的线上故障:
 * <pre>ERROR: column epr1_0.id does not exist —— Perhaps you meant to reference the column "epr1_0.pid".</pre>
 * 手建的 {@code edge_process_run} 漏了基类的 {@code id}/{@code created_at}/{@code updated_at},
 * 而当时根本没有脚本能对照。本测试把 {@code src/main/resources/db/*.sql} 和实体映射钉在一起:
 * 谁给实体加了字段却忘了改脚本,这里先红。
 *
 * <p>不连库——列名直接从 Hibernate 的映射元模型取,和运行时生成 SQL 用的是同一份。
 */
class SchemaDdlConsistencyTest {

    private static final Path DB_DIR = Path.of("src/main/resources/db");

    /**
     * 脚本能负责到什么程度,分两种:
     * <ul>
     *   <li>{@code CREATES}——脚本负责建这张表,于是要求它覆盖实体的每一列;</li>
     *   <li>{@code EXTENDS}——脚本只往已有的表上补列(表本身是历史遗留、别处建的),
     *       只能要求它提到的列都确实存在于映射中,不能要求完整。</li>
     * </ul>
     * 新增建表脚本时在这里登记,否则它不受本测试保护。
     */
    private enum Coverage { CREATES, EXTENDS }

    private record ScriptScope(String file, Coverage coverage, Class<?>... entities) {}

    private static final List<ScriptScope> SCRIPTS = List.of(
            new ScriptScope("edge_ops_tables.sql", Coverage.CREATES,
                    EdgeDevice.class, EdgeProcessRun.class, EdgeTelemetryLog.class,
                    EdgeTelemetryMetric.class, OpsChatSession.class),
            new ScriptScope("memory.sql", Coverage.CREATES,
                    StudentMemory.class, ConversationSummary.class),
            new ScriptScope("token_usage_record.sql", Coverage.CREATES,
                    TokenUsageRecord.class),
            new ScriptScope("schedule.sql", Coverage.CREATES,
                    AcademicTerm.class, HolidayEntry.class, LessonOccurrence.class),
            new ScriptScope("schedule.sql", Coverage.EXTENDS,
                    Lesson.class, TrainingSession.class));

    @Test
    void everyDdlScriptMatchesItsMappedColumns() throws IOException {
        List<String> problems = new ArrayList<>();

        for (ScriptScope scope : SCRIPTS) {
            Path ddl = DB_DIR.resolve(scope.file());
            assertThat(ddl).as("建表脚本不存在: %s", ddl).exists();

            Map<String, Set<String>> mapped = mappedColumns(scope.entities());
            Map<String, Set<String>> declared = declaredColumns(Files.readString(ddl));

            mapped.forEach((table, columns) -> {
                Set<String> got = declared.get(table);
                if (got == null || got.isEmpty()) {
                    problems.add(scope.file() + " 没有涉及表 " + table);
                    return;
                }
                if (scope.coverage() == Coverage.CREATES) {
                    Set<String> missing = new LinkedHashSet<>(columns);
                    missing.removeAll(got);
                    if (!missing.isEmpty()) {
                        problems.add(scope.file() + " 的表 " + table + " 缺列: " + missing);
                    }
                } else {
                    // 补列脚本:不要求完整,但它提到的列必须真的在映射里——
                    // 实体改了字段名而脚本没跟上时,这里会红
                    Set<String> unknown = new LinkedHashSet<>(got);
                    unknown.removeAll(columns);
                    if (!unknown.isEmpty()) {
                        problems.add(scope.file() + " 给表 " + table + " 补了映射里不存在的列: " + unknown);
                    }
                }
            });
        }
        assertThat(problems).as("建表脚本与实体映射不一致").isEmpty();
    }

    /**
     * 基类列最容易漏(就是它们漏了才出的线上故障),单独钉一遍,只查负责建表的脚本。
     * 实体映射了哪几个基类列就要求哪几个:只追加的流水表继承 BaseEntity,没有 updated_at。
     */
    @Test
    void everyCreatedTableDeclaresBaseColumns() throws IOException {
        for (ScriptScope scope : SCRIPTS) {
            if (scope.coverage() != Coverage.CREATES) {
                continue;
            }
            Map<String, Set<String>> declared = declaredColumns(
                    Files.readString(DB_DIR.resolve(scope.file())));
            mappedColumns(scope.entities()).forEach((table, columns) -> {
                Set<String> base = new LinkedHashSet<>(List.of("id", "created_at", "updated_at"));
                base.retainAll(columns);
                assertThat(declared.get(table))
                        .as("%s 的表 %s 缺基类列", scope.file(), table)
                        .containsAll(base);
            });
        }
    }

    // ---------- 实体侧 ----------

    private static Map<String, Set<String>> mappedColumns(Class<?>[] entities) {
        StandardServiceRegistry registry = new StandardServiceRegistryBuilder()
                .applySetting("hibernate.dialect", "org.hibernate.dialect.PostgreSQLDialect")
                // 不连库:否则 Hibernate 会去读 JDBC 元数据
                .applySetting("hibernate.boot.allow_jdbc_metadata_access", "false")
                // 与 Spring Boot 默认一致,保证未标 @Column 的字段推出同样的列名
                .applySetting("hibernate.physical_naming_strategy",
                        CamelCaseToUnderscoresNamingStrategy.class.getName())
                .build();
        try {
            MetadataSources sources = new MetadataSources(registry);
            for (Class<?> entity : entities) {
                sources.addAnnotatedClass(entity);
            }
            Metadata metadata = sources.buildMetadata();

            Map<String, Set<String>> result = new LinkedHashMap<>();
            for (PersistentClass pc : metadata.getEntityBindings()) {
                Set<String> columns = new LinkedHashSet<>();
                for (Column column : pc.getTable().getColumns()) {
                    columns.add(column.getName().toLowerCase());
                }
                result.put(pc.getTable().getName().toLowerCase(), columns);
            }
            return result;
        } finally {
            StandardServiceRegistryBuilder.destroy(registry);
        }
    }

    // ---------- 脚本侧 ----------

    private static final Pattern DO_BLOCK = Pattern.compile("DO\\s*\\$\\$.*?\\$\\$\\s*;", Pattern.DOTALL);
    private static final Pattern LINE_COMMENT = Pattern.compile("--[^\n]*");
    private static final Pattern CREATE_TABLE =
            Pattern.compile("CREATE\\s+TABLE\\s+IF\\s+NOT\\s+EXISTS\\s+(\\w+)\\s*\\((.*)", Pattern.DOTALL);
    private static final Pattern ALTER_TABLE = Pattern.compile("ALTER\\s+TABLE\\s+(\\w+)\\b", Pattern.DOTALL);
    private static final Pattern ADD_COLUMN =
            Pattern.compile("ADD\\s+COLUMN\\s+IF\\s+NOT\\s+EXISTS\\s+(\\w+)");

    /**
     * 从脚本里解析出每张表声明了哪些列。只看 CREATE TABLE 的列定义与 ALTER TABLE 的 ADD COLUMN;
     * DO 块里的动态 DDL 先剔除(它补的是基类三列,CREATE TABLE 里本来就有,不会漏判)。
     */
    private static Map<String, Set<String>> declaredColumns(String sql) {
        String cleaned = LINE_COMMENT.matcher(DO_BLOCK.matcher(sql).replaceAll(" ")).replaceAll(" ");
        Map<String, Set<String>> result = new LinkedHashMap<>();

        for (String statement : cleaned.split(";")) {
            Matcher create = CREATE_TABLE.matcher(statement.trim());
            if (create.lookingAt()) {
                Set<String> columns = result.computeIfAbsent(
                        create.group(1).toLowerCase(), k -> new LinkedHashSet<>());
                for (String entry : splitTopLevel(stripTrailingParen(create.group(2)))) {
                    String first = entry.trim().split("\\s+", 2)[0].toLowerCase();
                    if (!first.isEmpty() && !isTableLevelKeyword(first)) {
                        columns.add(first);
                    }
                }
                continue;
            }
            Matcher alter = ALTER_TABLE.matcher(statement);
            if (alter.find()) {
                Set<String> columns = result.computeIfAbsent(
                        alter.group(1).toLowerCase(), k -> new LinkedHashSet<>());
                Matcher add = ADD_COLUMN.matcher(statement);
                while (add.find()) {
                    columns.add(add.group(1).toLowerCase());
                }
            }
        }
        return result;
    }

    private static boolean isTableLevelKeyword(String token) {
        return token.equals("constraint") || token.equals("primary")
                || token.equals("unique") || token.equals("foreign") || token.equals("check");
    }

    /** CREATE TABLE 的列定义部分截到与开头括号配对的右括号为止 */
    private static String stripTrailingParen(String body) {
        int depth = 1;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return body.substring(0, i);
                }
            }
        }
        return body;
    }

    /** 按顶层逗号切分,忽略 NUMERIC(4,3) 这类括号里的逗号 */
    private static List<String> splitTopLevel(String s) {
        List<String> out = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            } else if (c == ',' && depth == 0) {
                out.add(s.substring(start, i));
                start = i + 1;
            }
        }
        out.add(s.substring(start));
        return out;
    }
}
