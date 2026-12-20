-- 手动暂停不绑定审批。旧版本在同一事务先写暂停事件，再写具体的工具申请。
ALTER TABLE flow_instance ADD COLUMN waiting_approval_id uuid;

-- 只认最近一次暂停后的申请，避免旧的待办覆盖后来的手动暂停。
UPDATE flow_instance f
SET waiting_approval_id = h.id
FROM hitl_request h
WHERE f.id = h.run_id AND f.tenant = h.tenant AND f.owner_id = h.subject
  AND f.status = 'PAUSED' AND h.status = 'PENDING'
  AND h.id::text = (
      SELECT event #>> '{value,approvalId}' FROM gw_event
      WHERE run_id = h.run_id
        AND (event->>'name' = 'approval_requested'
             OR (event->>'type' = 'STATE_DELTA' AND event #>> '{delta,0,value}' = 'PAUSED'))
      ORDER BY seq DESC LIMIT 1
  );
