-- 周期课程:学期、节假日、课次,以及课程与录制表的排课字段。
-- 本仓库没有迁移框架,建表脚本随代码走,上线前手动执行一次。脚本幂等,可重复执行。
--
-- 对应实体:
--   academic_term      com.cnsportiot.cloud.domain.entity.AcademicTerm
--   holiday_calendar   com.cnsportiot.cloud.domain.entity.HolidayEntry
--   lesson_occurrence  com.cnsportiot.cloud.domain.entity.LessonOccurrence
--   lesson             com.cnsportiot.cloud.domain.entity.Lesson           (只补列)
--   training_session   com.cnsportiot.cloud.domain.entity.TrainingSession  (只补列)
--
-- 三层关系:课程 1 对多 课次 1 对多 录制。
--   课程(lesson)是学期内不变的定义;课次(lesson_occurrence)是某一天的一次上课;
--   录制(training_session)是边缘端一次开始到结束的采集,一节课中途重启采集会有多段录制。
--
-- 课次 id 不是随机值,而是按 UUIDv5 由课程 id 与上课日期推导:
--   uuid_v5('e70974bb-6bd4-419e-9d08-290291bdaf40', 'occurrence:' || 小写课程id || ':' || 'YYYY-MM-DD')
-- 云端、边缘端、本脚本三处算法一致,边缘端断网时也能算出同一个 id。
-- 上课日期按学校所在时区(默认 Asia/Shanghai)计算,必须与 hoopshake.schedule.zone 一致。
--
-- 执行顺序:一 建表与补列,二 修补基类列,三 写入 2026 年节假日,四 回填历史数据,五 自检。
-- 第四步需要 uuid-ossp 扩展;没有权限创建扩展时该步会跳过并给出警告,其余各步不受影响。

-- 重复执行时"列已存在,跳过"之类的提示很多,屏蔽掉;脚本自己的结果用 INFO 输出,不受影响
SET client_min_messages = warning;


-- ============================================================
-- 一、建表与补列
-- ============================================================

-- 学期
CREATE TABLE IF NOT EXISTS academic_term (
    id          UUID         PRIMARY KEY,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),

    name        VARCHAR(64)  NOT NULL,
    start_date  DATE         NOT NULL,
    end_date    DATE         NOT NULL,
    CONSTRAINT uk_academic_term_name UNIQUE (name),
    CONSTRAINT ck_academic_term_range CHECK (start_date <= end_date)
);

ALTER TABLE academic_term
    ADD COLUMN IF NOT EXISTS name       VARCHAR(64),
    ADD COLUMN IF NOT EXISTS start_date DATE,
    ADD COLUMN IF NOT EXISTS end_date   DATE;

CREATE UNIQUE INDEX IF NOT EXISTS uk_academic_term_name ON academic_term (name);

COMMENT ON TABLE  academic_term            IS '学期。周期课的起止日期默认取所属学期的起止日';
COMMENT ON COLUMN academic_term.start_date IS '学期第一天(含)';
COMMENT ON COLUMN academic_term.end_date   IS '学期最后一天(含)';


-- 节假日与调休
CREATE TABLE IF NOT EXISTS holiday_calendar (
    id               UUID          PRIMARY KEY,
    created_at       TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ   NOT NULL DEFAULT now(),

    day              DATE          NOT NULL,
    kind             VARCHAR(16)   NOT NULL,
    name             VARCHAR(32)   NOT NULL,
    follows_weekday  INTEGER,
    source           VARCHAR(128),
    CONSTRAINT uk_holiday_calendar_date UNIQUE (day),
    CONSTRAINT ck_holiday_calendar_follows CHECK (
        follows_weekday IS NULL OR (kind = 'WORKDAY' AND follows_weekday BETWEEN 1 AND 7))
);

ALTER TABLE holiday_calendar
    ADD COLUMN IF NOT EXISTS day             DATE,
    ADD COLUMN IF NOT EXISTS kind            VARCHAR(16),
    ADD COLUMN IF NOT EXISTS name            VARCHAR(32),
    ADD COLUMN IF NOT EXISTS follows_weekday INTEGER,
    ADD COLUMN IF NOT EXISTS source          VARCHAR(128);

-- 第三步的 ON CONFLICT (day) 依赖这个唯一索引;表若是手工建的、缺了约束,这里补上
CREATE UNIQUE INDEX IF NOT EXISTS uk_holiday_calendar_date ON holiday_calendar (day);

COMMENT ON TABLE  holiday_calendar                 IS '法定节假日与调休。由管理员按国务院办公厅每年的通知导入';
COMMENT ON COLUMN holiday_calendar.kind            IS 'HOLIDAY 放假(当天的周期课取消) / WORKDAY 调休上班';
COMMENT ON COLUMN holiday_calendar.follows_weekday IS '仅 WORKDAY:当天按周几的课表上课(1=周一 … 7=周日);为空表示学校未安排,不额外加课';
COMMENT ON COLUMN holiday_calendar.source          IS '数据来源,如通知文号';


-- 课次
CREATE TABLE IF NOT EXISTS lesson_occurrence (
    id               UUID          PRIMARY KEY,
    created_at       TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ   NOT NULL DEFAULT now(),

    lesson_id        UUID          NOT NULL,
    occurrence_date  DATE          NOT NULL,
    starts_at        TIMESTAMPTZ   NOT NULL,
    ends_at          TIMESTAMPTZ   NOT NULL,
    seq_no           INTEGER,
    status           VARCHAR(16)   NOT NULL DEFAULT 'SCHEDULED',
    origin           VARCHAR(16)   NOT NULL,
    cancel_reason    VARCHAR(16),
    cancel_note      VARCHAR(128),
    CONSTRAINT uk_lesson_occurrence_day UNIQUE (lesson_id, occurrence_date)
);

ALTER TABLE lesson_occurrence
    ADD COLUMN IF NOT EXISTS lesson_id       UUID,
    ADD COLUMN IF NOT EXISTS occurrence_date DATE,
    ADD COLUMN IF NOT EXISTS starts_at       TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS ends_at         TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS seq_no          INTEGER,
    ADD COLUMN IF NOT EXISTS status          VARCHAR(16),
    ADD COLUMN IF NOT EXISTS origin          VARCHAR(16),
    ADD COLUMN IF NOT EXISTS cancel_reason   VARCHAR(16),
    ADD COLUMN IF NOT EXISTS cancel_note     VARCHAR(128);

-- 按课程取课次走这个唯一索引;按日期查(今天有哪些课)走下一个
CREATE UNIQUE INDEX IF NOT EXISTS uk_lesson_occurrence_day ON lesson_occurrence (lesson_id, occurrence_date);
CREATE INDEX IF NOT EXISTS idx_lesson_occurrence_date ON lesson_occurrence (occurrence_date, status);

COMMENT ON TABLE  lesson_occurrence                 IS '课次:某门课在某一天的一次上课。主键由课程 id 与日期按 UUIDv5 推导';
COMMENT ON COLUMN lesson_occurrence.occurrence_date IS '上课日期,学校所在时区';
COMMENT ON COLUMN lesson_occurrence.seq_no          IS '第几次课,按日期给未取消的课次编号;已取消的为空';
COMMENT ON COLUMN lesson_occurrence.status          IS 'SCHEDULED / ONGOING / FINISHED / CANCELLED,由录制状态推动';
COMMENT ON COLUMN lesson_occurrence.origin          IS 'SINGLE 单次课 / RULE 周期规则生成 / MAKEUP 教师补课 / AD_HOC 未排课日期收到录制时补建';
COMMENT ON COLUMN lesson_occurrence.cancel_reason   IS 'HOLIDAY 节假日(数据撤销后自动恢复) / TEACHER 教师取消(不会自动恢复)';
COMMENT ON COLUMN lesson_occurrence.cancel_note     IS '取消原因说明,放假取消时为节日名;补课时为补课说明';


-- 课程:排课字段。存量课程全部是单次课,schedule_type 默认 ONCE,其余列为空
ALTER TABLE lesson
    ADD COLUMN IF NOT EXISTS schedule_type VARCHAR(16) NOT NULL DEFAULT 'ONCE',
    ADD COLUMN IF NOT EXISTS term_id       UUID,
    ADD COLUMN IF NOT EXISTS weekday       INTEGER CHECK (weekday BETWEEN 1 AND 7),
    ADD COLUMN IF NOT EXISTS start_time    TIME,
    ADD COLUMN IF NOT EXISTS start_date    DATE,
    ADD COLUMN IF NOT EXISTS end_date      DATE;

CREATE INDEX IF NOT EXISTS idx_lesson_term ON lesson (term_id);

COMMENT ON COLUMN lesson.schedule_type IS 'ONCE 单次课(只看 scheduled_at) / WEEKLY 每周固定时间';
COMMENT ON COLUMN lesson.term_id       IS '周期课所属学期';
COMMENT ON COLUMN lesson.weekday       IS '周期课每周上课的星期,1=周一 … 7=周日';
COMMENT ON COLUMN lesson.start_time    IS '周期课开始时间,学校所在时区的本地时间';
COMMENT ON COLUMN lesson.start_date    IS '周期起始日期(含),默认取学期开始日';
COMMENT ON COLUMN lesson.end_date      IS '周期结束日期(含),默认取学期结束日';


-- 录制:所属课次
ALTER TABLE training_session
    ADD COLUMN IF NOT EXISTS occurrence_id UUID;

CREATE INDEX IF NOT EXISTS idx_training_session_occurrence ON training_session (occurrence_id);

COMMENT ON COLUMN training_session.occurrence_id IS '所属课次。改造前的历史录制由本脚本第四步回填;无课的独立录制为空';


-- ============================================================
-- 二、修补基类列
--
-- CREATE TABLE IF NOT EXISTS 对已存在的表不做任何事,表缺列既不补也不报错。
-- 业务列由上面的 ALTER 补齐;id / created_at / updated_at 与主键在这里统一处理,
-- 与 edge_ops_tables.sql、memory.sql 同一套逻辑。gen_random_uuid() 需要 PostgreSQL 13 及以上。
-- ============================================================

DO $$
DECLARE
    t         TEXT;
    pk_column TEXT;
BEGIN
    FOREACH t IN ARRAY ARRAY['academic_term', 'holiday_calendar', 'lesson_occurrence'] LOOP
        IF to_regclass(t) IS NULL THEN
            RAISE INFO '% : 表不存在,跳过', t;
            CONTINUE;
        END IF;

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
            RAISE INFO '% : 已补主键 (id)', t;
        ELSIF pk_column <> 'id' THEN
            EXECUTE format('CREATE UNIQUE INDEX IF NOT EXISTS %I ON %I (id)', 'uk_' || t || '_id', t);
            RAISE WARNING '% : 主键在 % 上而非 id,已补 id 列与唯一索引,未改主键,请人工确认', t, pk_column;
        END IF;
    END LOOP;
END $$;


-- ============================================================
-- 三、2026 年法定节假日
--
-- 来源:国务院办公厅关于 2026 年部分节假日安排的通知(国办发明电〔2025〕7号)。
-- 上线前请对照通知原文复核一遍。follows_weekday 一律留空:调休日按周几的课表上课由学校决定,
-- 学校有安排时由管理员在后台补填,补填后课次会自动重新同步。
-- 已存在的日期不覆盖(ON CONFLICT DO NOTHING),管理员在后台做过的更正不会被重跑脚本冲掉。
-- 插入语句都显式写 created_at / updated_at:表若由 Hibernate 或手工建出,这两列可能没有数据库默认值。
-- 2027 年的安排通常在 2026 年 11 月前后公布,届时通过管理接口 POST /api/admin/holidays/import 导入。
-- ============================================================

INSERT INTO holiday_calendar (id, created_at, updated_at, day, kind, name, follows_weekday, source)
SELECT gen_random_uuid(), now(), now(), v.day::date, v.kind, v.name, NULL, '国办发明电〔2025〕7号'
FROM (VALUES
    ('2026-01-01', 'HOLIDAY', '元旦'),
    ('2026-01-02', 'HOLIDAY', '元旦'),
    ('2026-01-03', 'HOLIDAY', '元旦'),
    ('2026-01-04', 'WORKDAY', '元旦调休上班'),
    ('2026-02-14', 'WORKDAY', '春节调休上班'),
    ('2026-02-15', 'HOLIDAY', '春节'),
    ('2026-02-16', 'HOLIDAY', '春节'),
    ('2026-02-17', 'HOLIDAY', '春节'),
    ('2026-02-18', 'HOLIDAY', '春节'),
    ('2026-02-19', 'HOLIDAY', '春节'),
    ('2026-02-20', 'HOLIDAY', '春节'),
    ('2026-02-21', 'HOLIDAY', '春节'),
    ('2026-02-22', 'HOLIDAY', '春节'),
    ('2026-02-23', 'HOLIDAY', '春节'),
    ('2026-02-28', 'WORKDAY', '春节调休上班'),
    ('2026-04-04', 'HOLIDAY', '清明节'),
    ('2026-04-05', 'HOLIDAY', '清明节'),
    ('2026-04-06', 'HOLIDAY', '清明节'),
    ('2026-05-01', 'HOLIDAY', '劳动节'),
    ('2026-05-02', 'HOLIDAY', '劳动节'),
    ('2026-05-03', 'HOLIDAY', '劳动节'),
    ('2026-05-04', 'HOLIDAY', '劳动节'),
    ('2026-05-05', 'HOLIDAY', '劳动节'),
    ('2026-05-09', 'WORKDAY', '劳动节调休上班'),
    ('2026-06-19', 'HOLIDAY', '端午节'),
    ('2026-06-20', 'HOLIDAY', '端午节'),
    ('2026-06-21', 'HOLIDAY', '端午节'),
    ('2026-09-20', 'WORKDAY', '国庆节调休上班'),
    ('2026-09-25', 'HOLIDAY', '中秋节'),
    ('2026-09-26', 'HOLIDAY', '中秋节'),
    ('2026-09-27', 'HOLIDAY', '中秋节'),
    ('2026-10-01', 'HOLIDAY', '国庆节'),
    ('2026-10-02', 'HOLIDAY', '国庆节'),
    ('2026-10-03', 'HOLIDAY', '国庆节'),
    ('2026-10-04', 'HOLIDAY', '国庆节'),
    ('2026-10-05', 'HOLIDAY', '国庆节'),
    ('2026-10-06', 'HOLIDAY', '国庆节'),
    ('2026-10-07', 'HOLIDAY', '国庆节'),
    ('2026-10-10', 'WORKDAY', '国庆节调休上班')
) AS v(day, kind, name)
ON CONFLICT (day) DO NOTHING;


-- ============================================================
-- 四、回填历史数据
--
-- 改造前每门课都是单次课。这一步做三件事:
--   1. 每门有 scheduled_at 的课程,在它的上课日期上建一个 SINGLE 课次;
--   2. 历史录制落在其他日期的(比如改过期、或在别的日子补录),在那些日期上建 AD_HOC 课次;
--   3. 给历史录制填上 occurrence_id,并按日期给课次编号。
-- 日期统一按 Asia/Shanghai 换算。学校不在东八区时,把下面 v_zone 改成 hoopshake.schedule.zone 的值。
-- 可以重复执行:已存在的课次不重复建,已填的 occurrence_id 不改。
-- ============================================================

DO $$
DECLARE
    v_ns      CONSTANT UUID := 'e70974bb-6bd4-419e-9d08-290291bdaf40';
    v_zone    CONSTANT TEXT := 'Asia/Shanghai';
    n_single  INTEGER;
    n_adhoc   INTEGER;
    n_linked  INTEGER;
    n_numbered INTEGER;
BEGIN
    BEGIN
        CREATE EXTENSION IF NOT EXISTS "uuid-ossp";
    EXCEPTION WHEN OTHERS THEN
        RAISE WARNING '无法创建扩展 uuid-ossp: %', SQLERRM;
    END;
    IF NOT EXISTS (SELECT 1 FROM pg_proc WHERE proname = 'uuid_generate_v5') THEN
        RAISE WARNING '缺少 uuid_generate_v5,跳过历史数据回填。请由数据库管理员执行 CREATE EXTENSION "uuid-ossp" 后重跑本脚本。'
                      '不回填时系统仍可运行:历史录制会在下一次状态上报时自动挂到课次上,'
                      '单次课在下次修改上课时间或收到新录制时生成课次';
        RETURN;
    END IF;

    -- 与 Java 端 OccurrenceIds 的已知测试向量比对,算法不一致时宁可不回填
    IF uuid_generate_v5(v_ns, 'occurrence:11111111-1111-1111-1111-111111111111:2026-10-14')
            <> 'f22c1a5d-e1c5-5cc0-ae7c-715bc796fa89'::uuid THEN
        RAISE EXCEPTION '课次 id 推导结果与应用不一致,中止回填';
    END IF;

    -- 1. 单次课的课次
    INSERT INTO lesson_occurrence (id, created_at, updated_at, lesson_id, occurrence_date, starts_at, ends_at,
                                   status, origin)
    SELECT uuid_generate_v5(v_ns, 'occurrence:' || lower(l.id::text) || ':'
                                   || to_char((l.scheduled_at AT TIME ZONE v_zone)::date, 'YYYY-MM-DD')),
           now(), now(),
           l.id,
           (l.scheduled_at AT TIME ZONE v_zone)::date,
           l.scheduled_at,
           l.scheduled_at + make_interval(mins => COALESCE(NULLIF(l.duration_minutes, 0), 90)),
           CASE l.status WHEN 'ONGOING' THEN 'ONGOING' WHEN 'FINISHED' THEN 'FINISHED' ELSE 'SCHEDULED' END,
           'SINGLE'
    FROM lesson l
    WHERE l.scheduled_at IS NOT NULL
      AND l.schedule_type = 'ONCE'           -- 周期课的课次由应用按规则生成,重跑脚本时不能插手
    ON CONFLICT DO NOTHING;
    GET DIAGNOSTICS n_single = ROW_COUNT;

    -- 2. 录制落在其他日期上的课次。录制日期取 recorded_at(边缘端开始采集的时刻),缺失时取入库时间
    INSERT INTO lesson_occurrence (id, created_at, updated_at, lesson_id, occurrence_date, starts_at, ends_at,
                                   status, origin)
    SELECT uuid_generate_v5(v_ns, 'occurrence:' || lower(s.lesson_id::text) || ':'
                                   || to_char(s.day, 'YYYY-MM-DD')),
           now(), now(),
           s.lesson_id,
           s.day,
           s.first_at,
           s.first_at + make_interval(mins => COALESCE(NULLIF(l.duration_minutes, 0), 90)),
           CASE WHEN s.any_open THEN 'ONGOING' ELSE 'FINISHED' END,
           'AD_HOC'
    FROM (
        SELECT ts.lesson_id,
               (COALESCE(ts.recorded_at, ts.created_at) AT TIME ZONE v_zone)::date AS day,
               min(COALESCE(ts.recorded_at, ts.created_at))                        AS first_at,
               bool_or(ts.status = 'CREATED')                                       AS any_open
        FROM training_session ts
        WHERE ts.lesson_id IS NOT NULL
        GROUP BY 1, 2
    ) s
    JOIN lesson l ON l.id = s.lesson_id
    ON CONFLICT DO NOTHING;
    GET DIAGNOSTICS n_adhoc = ROW_COUNT;

    -- 3. 历史录制挂上课次(只挂课程确实存在的;lesson_id 指向不存在的课程的录制留空,自检里会列出来)
    UPDATE training_session ts
    SET updated_at = now(),
        occurrence_id = uuid_generate_v5(v_ns, 'occurrence:' || lower(ts.lesson_id::text) || ':'
            || to_char((COALESCE(ts.recorded_at, ts.created_at) AT TIME ZONE v_zone)::date, 'YYYY-MM-DD'))
    WHERE ts.occurrence_id IS NULL
      AND ts.lesson_id IS NOT NULL
      AND EXISTS (SELECT 1 FROM lesson l WHERE l.id = ts.lesson_id);
    GET DIAGNOSTICS n_linked = ROW_COUNT;

    -- 编号:每门课未取消的课次按日期排第几次课
    UPDATE lesson_occurrence o
    SET seq_no = r.rn, updated_at = now()
    FROM (
        SELECT id, row_number() OVER (PARTITION BY lesson_id ORDER BY occurrence_date) AS rn
        FROM lesson_occurrence
        WHERE status <> 'CANCELLED'
    ) r
    WHERE o.id = r.id AND o.seq_no IS DISTINCT FROM r.rn;
    GET DIAGNOSTICS n_numbered = ROW_COUNT;

    RAISE INFO '回填完成:单次课课次 % 个,录制补建课次 % 个,录制挂上课次 % 段,重新编号 % 个',
        n_single, n_adhoc, n_linked, n_numbered;
END $$;


-- ============================================================
-- 五、自检
-- ============================================================

-- 新表都有基类三列
SELECT table_name,
       bool_or(column_name = 'id')         AS has_id,
       bool_or(column_name = 'created_at') AS has_created_at,
       bool_or(column_name = 'updated_at') AS has_updated_at
FROM information_schema.columns
WHERE table_schema = 'public'
  AND table_name IN ('academic_term', 'holiday_calendar', 'lesson_occurrence')
GROUP BY table_name
ORDER BY table_name;

-- 各项计数。sessions_without_occurrence 应为 0;不为 0 时多半是 lesson_id 指向了不存在的课程,
-- 正是本次要解决的 id 串用问题留下的历史数据,需要人工核对
SELECT (SELECT count(*) FROM lesson WHERE schedule_type = 'WEEKLY')                        AS weekly_lessons,
       (SELECT count(*) FROM lesson_occurrence)                                             AS occurrences,
       (SELECT count(*) FROM holiday_calendar WHERE day BETWEEN '2026-01-01' AND '2026-12-31') AS holidays_2026,
       (SELECT count(*) FROM training_session
         WHERE lesson_id IS NOT NULL AND occurrence_id IS NULL)                             AS sessions_without_occurrence;

-- 列出 lesson_id 指向不存在课程的录制,最多 20 条
SELECT ts.id AS session_id, ts.lesson_id, ts.recorded_at,
       EXISTS (SELECT 1 FROM training_session x WHERE x.id = ts.lesson_id) AS lesson_id_is_a_session
FROM training_session ts
WHERE ts.lesson_id IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM lesson l WHERE l.id = ts.lesson_id)
ORDER BY ts.recorded_at DESC NULLS LAST
LIMIT 20;
