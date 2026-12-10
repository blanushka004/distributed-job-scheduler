CREATE INDEX runs_by_status ON runs (status, id DESC);
CREATE INDEX runs_by_schedule ON runs (schedule_id, id DESC);
