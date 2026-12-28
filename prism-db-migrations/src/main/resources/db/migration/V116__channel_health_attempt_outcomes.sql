-- 只校正可由原始尝试明细核实的旧健康索引。保留未知 incomplete 与缺失明细的原判定。
update request_attempts a
set outcome = case when a.error_code is null then 'SUCCESS' else 'EXCLUDED' end
from request_logs l
where a.log_id = l.id and a.outcome = 'FAILURE'
  and ((a.status_code = 101 and a.error_code is null) or a.error_code in (
    'responses_cancelled', 'quota_settlement_pending', 'key_rate_limit_exceeded',
    'upstream_key_rate_limit_exceeded', 'daily_request_quota_exceeded',
    'daily_token_quota_exceeded', 'daily_cost_quota_exceeded'
  ))
  and exists (
    select 1 from jsonb_array_elements((case
        when l.attempts_json is json array and pg_input_is_valid(l.attempts_json, 'jsonb') then l.attempts_json
        else '[]'
    end)::jsonb) t
    where t->>'index' = a.attempt_index::text and t->>'channelId' = a.channel_id
      and coalesce(t->>'skipped', 'false') = 'false'
      and ((a.error_code is not null and t->>'errorCode' = a.error_code)
        or (a.error_code is null and t->>'statusCode' = '101' and t->>'forwardingMode' = 'websocket'
          and t->>'committed' = 'true' and t->>'errorCode' is null
          and t->>'upstreamErrorCode' is null and t->>'upstreamErrorStatusCode' is null))
  );
