import { describe, it } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const read = (path) => readFileSync(new URL(path, import.meta.url), 'utf8')

describe('UI 重构：桌面与移动端结构及无障碍回退约束', () => {
  it('App.vue 使用分组侧栏保留全部 9 个视图，并提供移动端底部快捷栏', () => {
    const app = read('../src/App.vue')
    const expectedLabels = [
      '提供商',
      '模型路由',
      '实时路由',
      '调用方密钥',
      '脱敏',
      '操作审计',
      '请求日志',
      '用量报表',
      '系统配置',
    ]
    assert.match(app, /navGroups/)
    assert.match(app, /接入与路由/)
    assert.match(app, /访问与安全/)
    assert.match(app, /观测与配置/)
    for (const label of expectedLabels) {
      assert.ok(app.includes(`label: '${label}'`), `缺少导航项 ${label}`)
    }
    const sidebarNavPos = app.indexOf('<nav class="nav" aria-label="管理导航">')
    const tabbarPos = app.indexOf('<nav class="mobile-tabbar" aria-label="快捷导航">')
    assert.notEqual(sidebarNavPos, -1, '缺少侧栏导航')
    assert.notEqual(tabbarPos, -1, '缺少移动端底部快捷栏')
    assert.ok(sidebarNavPos < tabbarPos, '侧栏导航必须位于底部快捷栏之前')
    assert.match(app, /event\.key === 'Escape'/)
  })

  it('ModelRoutesView.vue 移除重复 h1 和未定义 secondary 按钮样式', () => {
    const source = read('../src/components/ModelRoutesView.vue')
    assert.equal(source.includes('<h1'), false, '不应重复渲染 h1 标题')
    assert.equal(source.includes('button secondary'), false, '不应使用未定义的 .button.secondary')
    assert.match(source, /class="list-summary"/)
    assert.match(source, /class="search-box route-search-box"/)
    assert.match(source, /@media \(prefers-reduced-transparency: reduce\)/)
  })

  it('ClientKeysView.vue 与 AdminAuditLogsView.vue 提供移动端卡片视图和降低透明度回退', () => {
    for (const { file, listClass, cardClass, tableClass } of [
      {
        file: 'ClientKeysView.vue',
        listClass: 'client-keys-mobile-list',
        cardClass: 'client-key-mobile-card',
        tableClass: 'client-keys-table-view',
      },
      {
        file: 'AdminAuditLogsView.vue',
        listClass: 'audit-mobile-list',
        cardClass: 'audit-mobile-card',
        tableClass: 'audit-table-view',
      },
    ]) {
      const source = read(`../src/components/${file}`)
      const tablePos = source.indexOf('</table>')
      const mobilePos = source.indexOf(`class="${listClass}"`)
      assert.notEqual(tablePos, -1, `${file} 缺少桌面表格`)
      assert.notEqual(mobilePos, -1, `${file} 缺少移动端卡片列表`)
      assert.ok(tablePos < mobilePos, `${file} 移动端卡片列表应位于桌面表格之后`)
      assert.ok(source.includes(cardClass), `${file} 缺少卡片类名 ${cardClass}`)
      assert.ok(source.includes(tableClass), `${file} 缺少桌面表格容器类名 ${tableClass}`)
      assert.match(source, /@media \(prefers-reduced-transparency: reduce\)/)
    }
  })

  it('RedactionView.vue 提供降低透明度回退且移除窄屏写死搜索宽度', () => {
    const source = read('../src/components/RedactionView.vue')
    assert.match(source, /@media \(prefers-reduced-transparency: reduce\)/)
    assert.equal(source.includes('width: 140px;'), false, '移动端搜索框不应写死 140px 宽度')
  })

  it('LoginView.vue 包含移动端独立顶栏与棱镜能力介绍', () => {
    const source = read('../src/components/LoginView.vue')
    assert.match(source, /login-topbar-mobile/)
    assert.match(source, /login-theme-toggle-desktop/)
    assert.match(source, /login-capabilities/)
  })

  it('style.css 使用 100dvh 视口回退并覆盖移动端底部栏的降低透明度降级', () => {
    const css = read('../src/style.css')
    assert.match(css, /\.app-shell\s*\{[^}]*min-height:\s*100dvh/)
    assert.match(css, /\.sidebar\s*\{[^}]*height:\s*100dvh/)
    assert.match(css, /\.login-page\s*\{[^}]*min-height:\s*100dvh/)
    assert.match(css, /@media \(max-width: 768px\)[\s\S]*?\.mobile-tabbar/)
    assert.match(css, /@media \(max-width: 640px\)[\s\S]*?\.modal:not\(\.full\):not\(\.mobile-fullscreen\)::before/)
    const tail = css.slice(css.indexOf('@media (prefers-reduced-transparency: reduce)'))
    assert.match(tail, /\.mobile-tabbar/)
    assert.match(tail, /\.topbar/)
    assert.match(tail, /\.client-key-mobile-card/)
    assert.match(tail, /\.audit-mobile-card/)
    assert.match(tail, /\.usage-support-metrics/)
    const usage600 = css.slice(css.indexOf('@media (max-width: 600px) {\n  .report-head-actions'), css.indexOf('.usage-dimension-tabs {'))
    assert.equal(usage600.includes('.usage-chart-axis'), false, '不应在 600px 断点隐藏折线图横轴首尾标签')
  })

  it('ModelRoutesView.vue 支持移动端列表/详情钻取、复制模型 ID 与协议可读标签', () => {
    const source = read('../src/components/ModelRoutesView.vue')
    assert.match(source, /route-mobile-back/)
    assert.match(source, /is-mobile-detail/)
    assert.match(source, /aria-label="复制模型 ID"/)
    assert.match(source, /route-avail-dot/)
    assert.match(source, /route-avail-bar/)
    assert.match(source, /Chat Completions/)
    assert.equal(source.includes("from './CopyButton.vue'"), false, '不应新增测试未注册的 CopyButton 子组件依赖')
    assert.equal(source.includes("from './ProtocolIcon.vue'"), false, '不应新增测试未注册的 ProtocolIcon 子组件依赖')
  })

  it('RoutingScore.vue 提供内联分数进度条、三列分解卡与降低透明度回退', () => {
    const source = read('../src/components/RoutingScore.vue')
    assert.match(source, /routing-score-bar/)
    assert.match(source, /grid-template-columns:\s*repeat\(3,\s*minmax\(0,\s*1fr\)\)/)
    assert.match(source, /@media \(prefers-reduced-transparency: reduce\)/)
  })

  it('ModelRouteLiveView.vue 提供列头、移动端流向箭头、保留在途角标与降低透明度回退', () => {
    const source = read('../src/components/ModelRouteLiveView.vue')
    assert.match(source, /live-stage-columns/)
    assert.match(source, /live-mobile-flow-arrow/)
    const narrow = source.split('@media (max-width: 600px)')[1]?.split('@media (max-width: 380px)')[0] ?? ''
    assert.equal(narrow.includes('.live-route-count { display: none; }'), false, '移动端不应隐藏模型在途计数角标')
    assert.match(source, /@media \(prefers-reduced-transparency: reduce\)/)
  })

  it('style.css 移除旧版冲突的渠道映射与密钥页签规则，并提供全局 .check-row 样式', () => {
    const css = read('../src/style.css')
    assert.equal(css.includes('.channel-canonical-row {'), false, 'style.css 不应残留旧版 3 列 .channel-canonical-row 规则')
    assert.equal(css.includes('.channel-key-tabs {'), false, 'style.css 不应残留旧版横向 .channel-key-tabs 规则')
    assert.match(css, /\.check-row\s*\{[^}]*display:\s*flex/)
    assert.match(css, /\.request-overrides-details\s*\{[^}]*border:/)
  })

  it('ChannelsView.vue 修复模型映射重叠、对齐列宽、820px 协议换行并补齐移动端未定价提示', () => {
    const source = read('../src/components/ChannelsView.vue')
    assert.match(source, /\.channel-canonical-row\s*\{[^}]*grid-template-columns:\s*minmax\(0,\s*1fr\)/)
    assert.match(source, /\.channel-canonical-header,\s*\.channel-canonical-main\s*\{[^}]*grid-template-columns:\s*20px minmax\(0, 1\.15fr\) 28px minmax\(0, 1\.85fr\)/)
    assert.match(source, /@media \(max-width: 820px\)[\s\S]*?\.protocol-row\s*\{/)
    assert.match(source, /channel-mobile-price-warning/)
    assert.match(source, /channel-routing-card/)
  })

  it('ChannelKeyDisablePolicyModal.vue 与 ChannelKeyEditor.vue 修复警示类名、失效响应式规则与透明降级', () => {
    const policy = read('../src/components/ChannelKeyDisablePolicyModal.vue')
    assert.equal(policy.includes('callout warn"'), false, '不应使用未定义的 .callout.warn 类名')
    assert.match(policy, /callout warning/)
    assert.match(policy, /@media \(prefers-reduced-transparency: reduce\)/)

    const editor = read('../src/components/ChannelKeyEditor.vue')
    assert.doesNotMatch(editor, /\.channel-key-editor-head\s*\{[^}]*grid-template-columns/)
    assert.match(editor, /\.channel-key-quota,\s*\.channel-key-models-panel/)
  })

  it('ModelRoutesView.vue 在降低透明度模式下覆盖三个筛选选中态为实色回退', () => {
    const source = read('../src/components/ModelRoutesView.vue')
    const reduced = source.slice(source.indexOf('@media (prefers-reduced-transparency: reduce)'))
    for (const cls of ['is-all', 'is-available', 'is-unavailable']) {
      assert.match(
        reduced,
        new RegExp(`\\.route-pool-filter\\.${cls}\\.is-active\\s*\\{[^}]*background:[^;]*var\\(--panel\\)[^}]*border-color:[^;]*var\\(--panel\\)`),
        `${cls} 选中态背景与边框均应混合不透明 --panel`,
      )
    }
  })
})
