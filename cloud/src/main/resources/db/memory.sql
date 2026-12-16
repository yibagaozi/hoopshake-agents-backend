-- 对话记忆:长期学情记忆 + 会话滚动摘要。
-- 本仓库没有迁移框架(无 Flyway/Liquibase,也未开 ddl-auto),建表脚本随代码走,手动执行一次。
--
-- 对应实体:
--   student_memory       com.cnsportiot.cloud.domain.entity.StudentMemory
--   conversation_summary com.cnsportiot.cloud.domain.entity.ConversationSummary
--
-- 摘要单独一张表、按 session_id 索引,而不是在三张会话表里各加一遍同样的列:
-- 学生/教师/运维三条链路的消息都落在 chat_message、靠无外键的 chat_session_id 关联,
-- 所以摘要也按同一个 id 存一行,压缩逻辑就与会话类型无关。
--
-- 脚本幂等,可重复执行。

-- ============================================================
-- 【一】长期学情记忆
-- ============================================================

CREATE TABLE IF NOT EXISTS student_memory (
    id                UUID          PRIMARY KEY,
    created_at        TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ   NOT NULL DEFAULT now(),

    student_id        UUID          NOT NULL,
    kind              VARCHAR(16)   NOT NULL,
    content           TEXT          NOT NULL,
    action_type       VARCHAR(24),
    checkpoint_id     VARCHAR(64),
    importance        NUMERIC(4,3)  NOT NULL DEFAULT 0.500,
    status            VARCHAR(16)   NOT NULL DEFAULT 'ACTIVE',
    source            VARCHAR(16)   NOT NULL,
    evidence          JSONB,
    occurred_at       TIMESTAMPTZ   NOT NULL,
    last_confirmed_at TIMESTAMPTZ   NOT NULL,
    superseded_at     TIMESTAMPTZ,
    superseded_reason VARCHAR(255),
    created_by        UUID
);

-- 已存在但建歪的表:补列(CREATE TABLE IF NOT EXISTS 对已存在的表是彻底的 no-op)
ALTER TABLE student_memory
    ADD COLUMN IF NOT EXISTS student_id        UUID,
    ADD COLUMN IF NOT EXISTS kind              VARCHAR(16),
    ADD COLUMN IF NOT EXISTS content           TEXT,
    ADD COLUMN IF NOT EXISTS action_type       VARCHAR(24),
    ADD COLUMN IF NOT EXISTS checkpoint_id     VARCHAR(64),
    ADD COLUMN IF NOT EXISTS importance        NUMERIC(4,3),
    ADD COLUMN IF NOT EXISTS status            VARCHAR(16),
    ADD COLUMN IF NOT EXISTS source            VARCHAR(16),
    ADD COLUMN IF NOT EXISTS evidence          JSONB,
    ADD COLUMN IF NOT EXISTS occurred_at       TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS last_confirmed_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS superseded_at     TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS superseded_reason VARCHAR(255),
    ADD COLUMN IF NOT EXISTS created_by        UUID;

-- 召回:WHERE student_id = ? AND status = 'ACTIVE' ORDER BY last_confirmed_at DESC
CREATE INDEX IF NOT EXISTS idx_student_memory_student
    ON student_memory (student_id, status, last_confirmed_at);
-- 客观失效:按(学生, 检查点)定位待推翻的弱点
CREATE INDEX IF NOT EXISTS idx_student_memory_checkpoint
    ON student_memory (student_id, checkpoint_id, status);

COMMENT ON TABLE  student_memory                   IS '长期学情记忆:跨会话保留的、关于某个学生的稳定事实';
COMMENT ON COLUMN student_memory.kind              IS 'INJURY / GOAL / PREFERENCE / WEAKNESS / NOTE,决定衰减半衰期';
COMMENT ON COLUMN student_memory.status            IS 'ACTIVE / SUPERSEDED / REVOKED;只追加不物理删除,被推翻的留痕';
COMMENT ON COLUMN student_memory.source            IS 'TEACHER / STUDENT / SYSTEM,可信度不同';
COMMENT ON COLUMN student_memory.importance        IS '基础重要度 0..1;衰减在其之上按时间折减,不改这个值';
COMMENT ON COLUMN student_memory.last_confirmed_at IS '上次确认该事实仍成立的时刻,衰减从这里算起';
COMMENT ON COLUMN student_memory.checkpoint_id     IS '挂上它,这条记忆才可能被 instant_feedback 的客观测量推翻';
COMMENT ON COLUMN student_memory.evidence          IS '佐证:创建时的测量、推翻时的反馈样本';


-- ============================================================
-- 【二】会话滚动摘要
-- ============================================================

CREATE TABLE IF NOT EXISTS conversation_summary (
    id               UUID        PRIMARY KEY,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),

    session_id       UUID        NOT NULL,
    surface          VARCHAR(16) NOT NULL,
    summary          TEXT        NOT NULL,
    upto_message_id  UUID        NOT NULL,
    summary_tokens   INTEGER,
    compaction_count INTEGER     NOT NULL DEFAULT 0
);

-- 已存在但建歪的表:补列
ALTER TABLE conversation_summary
    ADD COLUMN IF NOT EXISTS session_id       UUID,
    ADD COLUMN IF NOT EXISTS surface          VARCHAR(16),
    ADD COLUMN IF NOT EXISTS summary          TEXT,
    ADD COLUMN IF NOT EXISTS upto_message_id  UUID,
    ADD COLUMN IF NOT EXISTS summary_tokens   INTEGER,
    ADD COLUMN IF NOT EXISTS compaction_count INTEGER NOT NULL DEFAULT 0;

-- 每会话最多一行;查询也只按它走
CREATE UNIQUE INDEX IF NOT EXISTS uk_conversation_summary_session
    ON conversation_summary (session_id);

COMMENT ON TABLE  conversation_summary                  IS '会话滚动摘要:滑出上下文窗口的较旧轮次被压缩成的文本';
COMMENT ON COLUMN conversation_summary.session_id       IS '指向 chat_session / teacher_chat_session / ops_chat_session 之一,无外键';
COMMENT ON COLUMN conversation_summary.surface          IS 'STUDENT / TEACHER / OPS;查询不靠它,仅供审计排查';
COMMENT ON COLUMN conversation_summary.upto_message_id  IS '摘要已覆盖到哪条消息(含);取待压缩区间时作为游标';
COMMENT ON COLUMN conversation_summary.compaction_count IS '已压缩次数;摘要质量随次数下降,排查时有用';


-- ============================================================
-- 【三】补基类三列:修已经建歪的表
--
-- 上面的 CREATE TABLE IF NOT EXISTS 对**已存在**的表是彻底的 no-op,表缺列它既不补也不报错。
-- 业务列由各自的 ALTER 补齐,基类的 id / created_at / updated_at 与主键在这里统一处理
-- (与 edge_ops_tables.sql 同一套逻辑——那次线上故障正是漏了这三列)。
-- gen_random_uuid() 需要 PostgreSQL 13+;更老的版本先 CREATE EXTENSION IF NOT EXISTS pgcrypto;
-- ============================================================

DO $$
DECLARE
    t         TEXT;
    pk_column TEXT;
BEGIN
    FOREACH t IN ARRAY ARRAY['student_memory', 'conversation_summary'] LOOP
        IF to_regclass(t) IS NULL THEN
            RAISE NOTICE '% : 表不存在,跳过', t;
            CONTINUE;
        END IF;

        -- id:先可空加列 → 回填 → 再收紧 NOT NULL,这样有存量行也能加
        EXECUTE format('ALTER TABLE %I ADD COLUMN IF NOT EXISTS id UUID', t);
        EXECUTE format('UPDATE %I SET id = gen_random_uuid() WHERE id IS NULL', t);
        EXECUTE format('ALTER TABLE %I ALTER COLUMN id SET NOT NULL', t);

        EXECUTE format(
            'ALTER TABLE %I ADD COLUMN IF NOT EXISTS created_at TIMESTAMPTZ NOT NULL DEFAULT now()', t);
        EXECUTE format(
            'ALTER TABLE %I ADD COLUMN IF NOT EXISTS updated_at TIMESTAMPTZ NOT NULL DEFAULT now()', t);

        pk_column := NULL;
        SELECT a.attname INTO pk_column
        FROM pg_constraint c
        JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = ANY (c.conkey)
        WHERE c.conrelid = t::regclass AND c.contype = 'p'
        LIMIT 1;

        IF pk_column IS NULL THEN
            EXECUTE format('ALTER TABLE %I ADD PRIMARY KEY (id)', t);
            RAISE NOTICE '% : 已补主键 (id)', t;
        ELSIF pk_column <> 'id' THEN
            -- 不动现有主键(改主键是破坏性的),但实体的 @Id 是 id,给它一个唯一索引兜底
            EXECUTE format('CREATE UNIQUE INDEX IF NOT EXISTS %I ON %I (id)', 'uk_' || t || '_id', t);
            RAISE NOTICE '% : 主键在 % 上而非 id,已补 id 列与唯一索引,未改主键,请人工确认', t, pk_column;
        END IF;
    END LOOP;
END $$;


-- ============================================================
-- 【四】自检
-- ============================================================
SELECT table_name,
       bool_or(column_name = 'id')         AS has_id,
       bool_or(column_name = 'created_at') AS has_created_at,
       bool_or(column_name = 'updated_at') AS has_updated_at
FROM information_schema.columns
WHERE table_schema = 'public'
  AND table_name IN ('student_memory', 'conversation_summary')
GROUP BY table_name
ORDER BY table_name;
