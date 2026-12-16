-- 运维侧表:边缘设备当前态、进程运行记录、遥测日志与指标、运维对话会话。
-- 本仓库没有迁移框架(无 Flyway/Liquibase,也未开 ddl-auto),建表脚本随代码走,手动执行一次。
--
-- 对应实体(com.cnsportiot.cloud.ops.entity):
--   edge_device            EdgeDevice
--   edge_process_run       EdgeProcessRun
--   edge_telemetry_log     EdgeTelemetryLog
--   edge_telemetry_metric  EdgeTelemetryMetric
--   ops_chat_session       OpsChatSession
--
-- 这些实体都继承 AuditableEntity,映射里有基类的 id / created_at / updated_at 三列。
-- 曾经手工建的 edge_process_run 漏了这三列,线上报错:
--   ERROR: column epr1_0.id does not exist  Hint: Perhaps you meant to reference the column "epr1_0.pid".
-- 第六部分的 DO 块专门修这种建歪的表。脚本幂等,可重复执行。

-- ============================================================
-- 一、边缘设备当前态(每台设备一行,心跳 upsert)
-- ============================================================

CREATE TABLE IF NOT EXISTS edge_device (
    id              UUID         PRIMARY KEY,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),

    device_id       VARCHAR(64)  NOT NULL,
    name            VARCHAR(64),
    court_id        VARCHAR(64),
    reported_status VARCHAR(24),
    app_version     VARCHAR(32),
    firmware        VARCHAR(32),
    ip_address      VARCHAR(45),
    metrics         JSONB,
    last_error      VARCHAR(255),
    last_seen_at    TIMESTAMPTZ  NOT NULL
);

ALTER TABLE edge_device
    ADD COLUMN IF NOT EXISTS device_id       VARCHAR(64),
    ADD COLUMN IF NOT EXISTS name            VARCHAR(64),
    ADD COLUMN IF NOT EXISTS court_id        VARCHAR(64),
    ADD COLUMN IF NOT EXISTS reported_status VARCHAR(24),
    ADD COLUMN IF NOT EXISTS app_version     VARCHAR(32),
    ADD COLUMN IF NOT EXISTS firmware        VARCHAR(32),
    ADD COLUMN IF NOT EXISTS ip_address      VARCHAR(45),
    ADD COLUMN IF NOT EXISTS metrics         JSONB,
    ADD COLUMN IF NOT EXISTS last_error      VARCHAR(255),
    ADD COLUMN IF NOT EXISTS last_seen_at    TIMESTAMPTZ;

CREATE UNIQUE INDEX IF NOT EXISTS uk_edge_device_device_id ON edge_device (device_id);
CREATE INDEX IF NOT EXISTS idx_edge_device_last_seen ON edge_device (last_seen_at);

-- ============================================================
-- 二、边缘进程运行记录(算法、录制等子进程每次启动一行)
-- ============================================================

CREATE TABLE IF NOT EXISTS edge_process_run (
    id            UUID         PRIMARY KEY,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),

    run_id        UUID         NOT NULL,
    edge_id       VARCHAR(64)  NOT NULL,
    process_type  VARCHAR(32)  NOT NULL,
    process_name  VARCHAR(64)  NOT NULL,
    command       TEXT,
    work_dir      TEXT,
    started_at    TIMESTAMPTZ  NOT NULL,
    finished_at   TIMESTAMPTZ,
    duration_ms   BIGINT,
    pid           BIGINT,
    exit_code     INTEGER,
    status        VARCHAR(24)  NOT NULL,
    timeout_ms    BIGINT,
    restart_count INTEGER,
    attrs         JSONB
);

ALTER TABLE edge_process_run
    ADD COLUMN IF NOT EXISTS run_id        UUID,
    ADD COLUMN IF NOT EXISTS edge_id       VARCHAR(64),
    ADD COLUMN IF NOT EXISTS process_type  VARCHAR(32),
    ADD COLUMN IF NOT EXISTS process_name  VARCHAR(64),
    ADD COLUMN IF NOT EXISTS command       TEXT,
    ADD COLUMN IF NOT EXISTS work_dir      TEXT,
    ADD COLUMN IF NOT EXISTS started_at    TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS finished_at   TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS duration_ms   BIGINT,
    ADD COLUMN IF NOT EXISTS pid           BIGINT,
    ADD COLUMN IF NOT EXISTS exit_code     INTEGER,
    ADD COLUMN IF NOT EXISTS status        VARCHAR(24),
    ADD COLUMN IF NOT EXISTS timeout_ms    BIGINT,
    ADD COLUMN IF NOT EXISTS restart_count INTEGER,
    ADD COLUMN IF NOT EXISTS attrs         JSONB;

CREATE UNIQUE INDEX IF NOT EXISTS uk_edge_process_run_run ON edge_process_run (run_id);
CREATE INDEX IF NOT EXISTS idx_epr_edge_time   ON edge_process_run (edge_id, started_at);
CREATE INDEX IF NOT EXISTS idx_epr_type_time   ON edge_process_run (process_type, started_at);
CREATE INDEX IF NOT EXISTS idx_epr_status_time ON edge_process_run (status, started_at);

-- ============================================================
-- 三、遥测日志(按 event_id 幂等)
-- ============================================================

CREATE TABLE IF NOT EXISTS edge_telemetry_log (
    id            UUID          PRIMARY KEY,
    created_at    TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ   NOT NULL DEFAULT now(),

    event_id      VARCHAR(64)   NOT NULL,
    edge_id       VARCHAR(64)   NOT NULL,
    occurred_at   TIMESTAMPTZ   NOT NULL,
    level         VARCHAR(8)    NOT NULL,
    source        VARCHAR(16)   NOT NULL,
    logger        VARCHAR(255),
    message       TEXT,
    error_class   VARCHAR(255),
    error_message TEXT,
    stack_trace   TEXT,
    process_type  VARCHAR(32),
    process_name  VARCHAR(64),
    run_id        UUID,
    pid           BIGINT,
    session_id    VARCHAR(64),
    lesson_id     UUID,
    camera_id     VARCHAR(32),
    operation     VARCHAR(64),
    attrs         JSONB
);

ALTER TABLE edge_telemetry_log
    ADD COLUMN IF NOT EXISTS event_id      VARCHAR(64),
    ADD COLUMN IF NOT EXISTS edge_id       VARCHAR(64),
    ADD COLUMN IF NOT EXISTS occurred_at   TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS level         VARCHAR(8),
    ADD COLUMN IF NOT EXISTS source        VARCHAR(16),
    ADD COLUMN IF NOT EXISTS logger        VARCHAR(255),
    ADD COLUMN IF NOT EXISTS message       TEXT,
    ADD COLUMN IF NOT EXISTS error_class   VARCHAR(255),
    ADD COLUMN IF NOT EXISTS error_message TEXT,
    ADD COLUMN IF NOT EXISTS stack_trace   TEXT,
    ADD COLUMN IF NOT EXISTS process_type  VARCHAR(32),
    ADD COLUMN IF NOT EXISTS process_name  VARCHAR(64),
    ADD COLUMN IF NOT EXISTS run_id        UUID,
    ADD COLUMN IF NOT EXISTS pid           BIGINT,
    ADD COLUMN IF NOT EXISTS session_id    VARCHAR(64),
    ADD COLUMN IF NOT EXISTS lesson_id     UUID,
    ADD COLUMN IF NOT EXISTS camera_id     VARCHAR(32),
    ADD COLUMN IF NOT EXISTS operation     VARCHAR(64),
    ADD COLUMN IF NOT EXISTS attrs         JSONB;

CREATE UNIQUE INDEX IF NOT EXISTS uk_edge_telemetry_log_event ON edge_telemetry_log (event_id);
CREATE INDEX IF NOT EXISTS idx_etl_edge_time    ON edge_telemetry_log (edge_id, occurred_at);
CREATE INDEX IF NOT EXISTS idx_etl_level_time   ON edge_telemetry_log (level, occurred_at);
CREATE INDEX IF NOT EXISTS idx_etl_source_time  ON edge_telemetry_log (source, occurred_at);
CREATE INDEX IF NOT EXISTS idx_etl_session_time ON edge_telemetry_log (session_id, occurred_at);
CREATE INDEX IF NOT EXISTS idx_etl_run_time     ON edge_telemetry_log (run_id, occurred_at);

-- ============================================================
-- 四、遥测指标(按 event_id 幂等)
-- ============================================================

CREATE TABLE IF NOT EXISTS edge_telemetry_metric (
    id           UUID              PRIMARY KEY,
    created_at   TIMESTAMPTZ       NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ       NOT NULL DEFAULT now(),

    event_id     VARCHAR(64)       NOT NULL,
    edge_id      VARCHAR(64)       NOT NULL,
    occurred_at  TIMESTAMPTZ       NOT NULL,
    metric_name  VARCHAR(128)      NOT NULL,
    value        DOUBLE PRECISION  NOT NULL,
    unit         VARCHAR(16),
    session_id   VARCHAR(64),
    lesson_id    UUID,
    camera_id    VARCHAR(32),
    process_type VARCHAR(32),
    process_name VARCHAR(64),
    dims         JSONB
);

ALTER TABLE edge_telemetry_metric
    ADD COLUMN IF NOT EXISTS event_id     VARCHAR(64),
    ADD COLUMN IF NOT EXISTS edge_id      VARCHAR(64),
    ADD COLUMN IF NOT EXISTS occurred_at  TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS metric_name  VARCHAR(128),
    ADD COLUMN IF NOT EXISTS value        DOUBLE PRECISION,
    ADD COLUMN IF NOT EXISTS unit         VARCHAR(16),
    ADD COLUMN IF NOT EXISTS session_id   VARCHAR(64),
    ADD COLUMN IF NOT EXISTS lesson_id    UUID,
    ADD COLUMN IF NOT EXISTS camera_id    VARCHAR(32),
    ADD COLUMN IF NOT EXISTS process_type VARCHAR(32),
    ADD COLUMN IF NOT EXISTS process_name VARCHAR(64),
    ADD COLUMN IF NOT EXISTS dims         JSONB;

CREATE UNIQUE INDEX IF NOT EXISTS uk_edge_telemetry_metric_event ON edge_telemetry_metric (event_id);
CREATE INDEX IF NOT EXISTS idx_etm_metric_time ON edge_telemetry_metric (metric_name, occurred_at);
CREATE INDEX IF NOT EXISTS idx_etm_edge_time   ON edge_telemetry_metric (edge_id, occurred_at);

-- ============================================================
-- 五、运维对话会话(消息复用 chat_message)
-- ============================================================

CREATE TABLE IF NOT EXISTS ops_chat_session (
    id               UUID         PRIMARY KEY,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),

    owner_account_id UUID         NOT NULL,
    title            VARCHAR(64),
    deleted          BOOLEAN      NOT NULL DEFAULT false
);

ALTER TABLE ops_chat_session
    ADD COLUMN IF NOT EXISTS owner_account_id UUID,
    ADD COLUMN IF NOT EXISTS title            VARCHAR(64),
    ADD COLUMN IF NOT EXISTS deleted          BOOLEAN NOT NULL DEFAULT false;


-- ============================================================
-- 六、补基类三列与主键:修已经建歪的表
--
-- CREATE TABLE IF NOT EXISTS 对已存在的表不做任何事,表缺列它既不补也不报错。
-- 业务列由上面各自的 ALTER 补齐,基类的 id / created_at / updated_at 与主键在这里统一处理。
-- gen_random_uuid() 需要 PostgreSQL 13 及以上;更老的版本先执行 CREATE EXTENSION IF NOT EXISTS pgcrypto;
-- ============================================================

DO $$
DECLARE
    t         TEXT;
    pk_column TEXT;
BEGIN
    FOREACH t IN ARRAY ARRAY['edge_device', 'edge_process_run', 'edge_telemetry_log',
                             'edge_telemetry_metric', 'ops_chat_session'] LOOP
        IF to_regclass(t) IS NULL THEN
            RAISE NOTICE '% : 表不存在,跳过', t;
            CONTINUE;
        END IF;

        -- id:先可空加列,回填,再收紧 NOT NULL,这样已有数据行也能加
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
            -- 不改现有主键(改主键有破坏性),但实体的 @Id 是 id,补一个唯一索引兜底
            EXECUTE format('CREATE UNIQUE INDEX IF NOT EXISTS %I ON %I (id)', 'uk_' || t || '_id', t);
            RAISE NOTICE '% : 主键在 % 上而非 id,已补 id 列与唯一索引,未改主键,请人工确认', t, pk_column;
        END IF;
    END LOOP;
END $$;

-- 会话列表按 updated_at 倒序;放在补列之后,建歪的旧表此时才有 updated_at
CREATE INDEX IF NOT EXISTS idx_ops_chat_session_owner ON ops_chat_session (owner_account_id, updated_at);

-- ============================================================
-- 七、自检:每张表都应三列齐全
-- ============================================================
SELECT table_name,
       bool_or(column_name = 'id')         AS has_id,
       bool_or(column_name = 'created_at') AS has_created_at,
       bool_or(column_name = 'updated_at') AS has_updated_at
FROM information_schema.columns
WHERE table_schema = 'public'
  AND table_name IN ('edge_device', 'edge_process_run', 'edge_telemetry_log',
                     'edge_telemetry_metric', 'ops_chat_session')
GROUP BY table_name
ORDER BY table_name;
