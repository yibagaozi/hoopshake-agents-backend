-- token 用量流水。对应实体 com.cnsportiot.cloud.domain.entity.TokenUsageRecord。
-- 本仓库没有迁移框架,建表脚本随代码走,手动执行一次。脚本幂等,可重复执行。
--
-- 该实体继承 BaseEntity,只有 id 与 created_at 两个基类列,没有 updated_at(流水只追加不更新)。
-- 周配额按 account_id + occurred_at 聚合,source = 'MEMORY_SUMMARY'(会话摘要压缩)不计入配额。

CREATE TABLE IF NOT EXISTS token_usage_record (
    id                UUID         PRIMARY KEY,
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),

    account_id        UUID         NOT NULL,
    account_role      VARCHAR(16),
    source            VARCHAR(32)  NOT NULL,
    model             VARCHAR(64),
    tier              VARCHAR(16),
    prompt_tokens     INTEGER      NOT NULL DEFAULT 0,
    completion_tokens INTEGER      NOT NULL DEFAULT 0,
    total_tokens      INTEGER      NOT NULL DEFAULT 0,
    estimated         BOOLEAN      NOT NULL DEFAULT false,
    session_id        UUID,
    finish_reason     VARCHAR(32),
    occurred_at       TIMESTAMPTZ  NOT NULL
);

ALTER TABLE token_usage_record
    ADD COLUMN IF NOT EXISTS account_id        UUID,
    ADD COLUMN IF NOT EXISTS account_role      VARCHAR(16),
    ADD COLUMN IF NOT EXISTS source            VARCHAR(32),
    ADD COLUMN IF NOT EXISTS model             VARCHAR(64),
    ADD COLUMN IF NOT EXISTS tier              VARCHAR(16),
    ADD COLUMN IF NOT EXISTS prompt_tokens     INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS completion_tokens INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS total_tokens      INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS estimated         BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN IF NOT EXISTS session_id        UUID,
    ADD COLUMN IF NOT EXISTS finish_reason     VARCHAR(32),
    ADD COLUMN IF NOT EXISTS occurred_at       TIMESTAMPTZ;

CREATE INDEX IF NOT EXISTS idx_tur_account_time ON token_usage_record (account_id, occurred_at);
CREATE INDEX IF NOT EXISTS idx_tur_time         ON token_usage_record (occurred_at);
CREATE INDEX IF NOT EXISTS idx_tur_source_time  ON token_usage_record (source, occurred_at);

-- 补基类列与主键:表若已被手工建过且漏了 id / created_at
DO $$
DECLARE
    pk_column TEXT;
BEGIN
    ALTER TABLE token_usage_record ADD COLUMN IF NOT EXISTS id UUID;
    UPDATE token_usage_record SET id = gen_random_uuid() WHERE id IS NULL;
    ALTER TABLE token_usage_record ALTER COLUMN id SET NOT NULL;
    ALTER TABLE token_usage_record ADD COLUMN IF NOT EXISTS created_at TIMESTAMPTZ NOT NULL DEFAULT now();

    SELECT a.attname INTO pk_column
    FROM pg_constraint c
    JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = ANY (c.conkey)
    WHERE c.conrelid = 'token_usage_record'::regclass AND c.contype = 'p'
    LIMIT 1;
    IF pk_column IS NULL THEN
        ALTER TABLE token_usage_record ADD PRIMARY KEY (id);
        RAISE NOTICE 'token_usage_record : 已补主键 (id)';
    ELSIF pk_column <> 'id' THEN
        CREATE UNIQUE INDEX IF NOT EXISTS uk_token_usage_record_id ON token_usage_record (id);
        RAISE NOTICE 'token_usage_record : 主键在 % 上而非 id,已补唯一索引,请人工确认', pk_column;
    END IF;
END $$;
