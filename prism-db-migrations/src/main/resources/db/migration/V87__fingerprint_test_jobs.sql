create table fingerprint_test_jobs (
    job_id varchar(64) primary key,
    status varchar(20) not null,
    request_json text not null,
    run_id bigint,
    error text,
    created_at bigint not null,
    completed_at bigint,
    constraint ck_fingerprint_test_jobs_result check (
        (status = 'running' and run_id is null and error is null)
        or (status = 'completed' and run_id is not null and error is null)
        or (status = 'failed' and run_id is null and error is not null)
    )
);

create index idx_fingerprint_test_jobs_status on fingerprint_test_jobs (status);
