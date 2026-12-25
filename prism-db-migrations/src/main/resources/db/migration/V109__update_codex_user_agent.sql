update upstream_header_profile_versions
set headers = format(
    '{"User-Agent":"codex-tui/%1$s (Ubuntu 26.4.0; x86_64) VTE/8400 (codex-tui; %1$s)","originator":"codex-tui","version":"%1$s"}',
    version
)
where profile_id = 'codex'
  and name = 'Codex'
  and source = 'github:openai/codex'
  and version ~ '^[0-9A-Za-z][0-9A-Za-z._+-]{0,99}$'
  and headers = format(
      '{"User-Agent":"codex_cli_rs/%1$s (Linux; x86_64)","originator":"codex_cli_rs","version":"%1$s"}',
      version
  );
