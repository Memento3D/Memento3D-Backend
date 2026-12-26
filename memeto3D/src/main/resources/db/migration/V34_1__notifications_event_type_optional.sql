-- V34.1: let notifications be saved again.
-- V15 replaced notifications.event_type with "type" but left event_type NOT NULL. The application only writes "type",
-- so on PostgreSQL every insert into this table failed. The old column is kept (it may hold data) but is optional now.
-- Numbered 34.1 because V35 and V36 are already assigned to other planned work.
DO $$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM information_schema.columns
        WHERE table_schema = 'public'
          AND table_name = 'notifications'
          AND column_name = 'event_type'
    ) THEN
        ALTER TABLE public.notifications ALTER COLUMN event_type DROP NOT NULL;
    END IF;
END $$;
