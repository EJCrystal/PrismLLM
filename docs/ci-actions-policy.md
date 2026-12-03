# GitHub Actions 策略：迁移不可变性检查

GitHub 自 2026-12-02 起在 public 仓库默认阻止 `pull_request_target`。本仓库只对
`.github/workflows/migration-immutability.yml` 放行该事件，其他工作流不受影响：

- 策略名称：`Allow trusted migration immutability workflow`
- 作用范围：仅 `.github/workflows/migration-immutability.yml`
- 允许事件：`pull_request_target`、`push`
- 工作流只检出 base SHA，读取 PR diff，不执行 PR 代码；权限保持 `contents: read`

策略可在仓库 **Settings → Actions → Policies** 中查看，也可用以下 API 重建：

```json
{
  "name": "Allow trusted migration immutability workflow",
  "enforcement": "active",
  "conditions": {
    "workflow_path": {
      "include": [".github/workflows/migration-immutability.yml"],
      "exclude": []
    }
  },
  "rules": [
    {
      "type": "restrict_action_events",
      "parameters": {
        "allowed_events": ["pull_request_target", "push"]
      }
    }
  ]
}
```

不要把 `pull_request_target` 放行到其他工作流，也不要让该工作流检出或执行 PR head 代码。
