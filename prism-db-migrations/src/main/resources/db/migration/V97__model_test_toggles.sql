alter table model_test_settings
    add column iq_test_enabled boolean not null default true,
    add column fingerprint_test_enabled boolean not null default true;
