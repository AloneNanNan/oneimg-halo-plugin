<template>
  <div class="sync">
    <div class="sync__notice">
      <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="10"/><line x1="12" y1="16" x2="12" y2="12"/><line x1="12" y1="8" x2="12.01" y2="8"/></svg>
      请在附件页面添加初春图床存储策略（API 地址、Token、存储桶 ID）。
    </div>
    <div class="sync__card">
      <div class="sync__card-header">
        <span class="sync__card-icon">
          <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M21 12a9 9 0 1 1-9-9c2.52 0 4.93 1 6.74 2.74L21 8" /><path d="M21 3v5h-5" /></svg>
        </span>
        <div>
          <div class="sync__card-title">一键同步清理</div>
          <div class="sync__card-desc">将初春图床图片同步至 Halo 附件库，已存在的自动跳过，失效附件自动删除</div>
        </div>
      </div>
      <button
        class="sync__btn"
        :class="{ 'sync__btn--loading': syncing }"
        :disabled="syncing"
        @click="startSync"
      >
        <svg v-if="syncing" class="sync__btn-spinner" viewBox="0 0 24 24" fill="none">
          <circle cx="12" cy="12" r="10" stroke="currentColor" stroke-width="3" stroke-opacity="0.25"/>
          <path d="M12 2a10 10 0 0 1 10 10" stroke="currentColor" stroke-width="3" stroke-linecap="round"/>
        </svg>
        <svg v-else width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><polygon points="5 3 19 12 5 21 5 3"/></svg>
        {{ syncing ? '同步中' : '开始同步' }}
      </button>
    </div>

    <div v-if="errorMsg" class="sync__error">
      <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="10"/><line x1="15" y1="9" x2="9" y2="15"/><line x1="9" y1="9" x2="15" y2="15"/></svg>
      <span>{{ errorMsg }}</span>
      <button class="sync__error-close" @click="errorMsg = ''">
        <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><line x1="18" y1="6" x2="6" y2="18"/><line x1="6" y1="6" x2="18" y2="18"/></svg>
      </button>
    </div>

    <div class="sync__log">
      <div class="sync__log-bar">
        <span class="sync__log-label">日志</span>
        <span class="sync__log-badge" :class="statusClass">{{ statusText }}</span>
      </div>
      <pre class="sync__log-body" ref="logEl">{{ logs || '点击「开始同步」执行操作' }}</pre>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref, computed, nextTick, onUnmounted } from 'vue';

const syncing = ref(false);
const done = ref(false);
const failed = ref(false);
const logs = ref('');
const errorMsg = ref('');
const logEl = ref<HTMLElement>();
let pollTimer: ReturnType<typeof setInterval> | null = null;

// 「失败 — 」是后端所有致命错误的统一前缀（单张图片失败用的是「失败:」），据此判定整体失败
const FAIL_KEYWORDS = ['失败 — ', 'HTTP 40', 'HTTP 50', '请求失败', '内部错误', '同步终止', '业务错误', 'JSON 解析失败', '获取现有附件失败'];

function isFailed(log: string): boolean {
  return FAIL_KEYWORDS.some(kw => log.includes(kw));
}

const statusText = computed(() => {
  if (syncing.value) return '运行中';
  if (failed.value) return '失败';
  if (done.value) return '已完成';
  return '待执行';
});

const statusClass = computed(() => {
  if (syncing.value) return 'sync__log-badge--running';
  if (failed.value) return 'sync__log-badge--failed';
  if (done.value) return 'sync__log-badge--done';
  return 'sync__log-badge--idle';
});

async function startSync() {
  syncing.value = true;
  done.value = false;
  failed.value = false;
  logs.value = '';
  errorMsg.value = '';

  try {
    const resp = await fetch('/apis/oneimg.halo.run/v1alpha1/sync/start', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
    });
    if (!resp.ok) {
      logs.value = `请求失败 (HTTP ${resp.status})`;
      syncing.value = false;
      done.value = true;
      failed.value = true;
      return;
    }
    const data = await resp.json();
    const sessionId = data.sessionId;
    if (!sessionId) {
      // 后端在「未配置策略 / 已有同步在跑」等情况下用 200 + error 返回，原因要直接展示出来
      errorMsg.value = data.error || '无法获取同步会话 ID，请检查存储策略配置是否正确。';
      syncing.value = false;
      done.value = true;
      failed.value = true;
      return;
    }

    pollTimer = setInterval(async () => {
      try {
        const logResp = await fetch(
          `/apis/oneimg.halo.run/v1alpha1/sync/logs?sessionId=${encodeURIComponent(sessionId)}`,
        );
        if (!logResp.ok) {
          // 覆盖而不是追加：每秒失败都往日志区写一行，挂一晚会撑出几万行
          errorMsg.value = `获取同步日志失败（HTTP ${logResp.status}），将自动重试`;
          return;
        }
        const logData = await logResp.json();
        // 轮询期间 errorMsg 只可能来自上一次轮询失败，取到数据说明已恢复，撤掉提示
        errorMsg.value = '';
        logs.value = (logData.log as string) || '';
        await nextTick();
        if (logEl.value) logEl.value.scrollTop = logEl.value.scrollHeight;
        if (logData.done) {
          cleanup();
          syncing.value = false;
          done.value = true;
          if (logData.error) {
            // 会话过期等情况下后端只给 error，不给失败日志
            errorMsg.value = String(logData.error);
            failed.value = true;
          } else {
            failed.value = isFailed(logs.value);
          }
        }
      } catch (e) {
        if (!done.value) {
          errorMsg.value = `获取同步日志失败：${e instanceof Error ? e.message : String(e)}，将自动重试`;
        }
      }
    }, 1000);
  } catch (e) {
    errorMsg.value = `同步启动失败: ${e instanceof Error ? e.message : String(e)}`;
    syncing.value = false;
    done.value = true;
    failed.value = true;
  }
}

function cleanup() { if (pollTimer) { clearInterval(pollTimer); pollTimer = null; } }
onUnmounted(cleanup);
</script>

<style scoped>
/* ── 设计令牌（与 Halo Tailwind 调色板一致）── */
.sync {
  --oneimg-bg-card: #f8fafc;
  --oneimg-bg-blue: #eff6ff;
  --oneimg-bg-error: #fef2f2;
  --oneimg-bg-done: #f0fdf4;
  --oneimg-bg-idle: #f1f5f9;
  --oneimg-bg-hover: #f3f4f6;
  --oneimg-bg-white: #fff;

  --oneimg-text-primary: #1e293b;
  --oneimg-text-secondary: #475569;
  --oneimg-text-muted: #94a3b8;
  --oneimg-text-log: #334155;
  --oneimg-text-idle: #64748b;

  --oneimg-accent: #3b82f6;
  --oneimg-accent-border: #93c5fd;
  --oneimg-text-green: #16a34a;
  --oneimg-text-red: #dc2626;

  --oneimg-border: #d1d5db;
  --oneimg-border-hover: #9ca3af;
  --oneimg-border-light: #e2e8f0;
  --oneimg-border-error: #fecaca;

  display: flex;
  flex-direction: column;
  gap: 16px;
}

/* ── 配置提示 ── */
.sync__notice {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 14px;
  background: var(--oneimg-bg-blue);
  color: var(--oneimg-accent);
  font-size: 13px;
  line-height: 1.5;
}

.sync__notice svg {
  flex-shrink: 0;
  opacity: 0.7;
}

/* ── 操作卡片 ── */
.sync__card {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 16px 20px;
  background: var(--oneimg-bg-card);
}

.sync__card-header {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  min-width: 0;
}

.sync__card-icon {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 36px;
  height: 36px;
  border-radius: 8px;
  background: var(--oneimg-bg-blue);
  color: var(--oneimg-accent);
  flex-shrink: 0;
}

.sync__card-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--oneimg-text-primary);
  margin-bottom: 2px;
}

.sync__card-desc {
  font-size: 12px;
  color: var(--oneimg-text-muted);
  line-height: 1.5;
}

/* ── 按钮 ── */
.sync__btn {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 8px 20px;
  border: 1px solid var(--oneimg-border);
  border-radius: 8px;
  background: var(--oneimg-bg-white);
  color: var(--oneimg-text-secondary);
  font-size: 13px;
  font-weight: 500;
  cursor: pointer;
  flex-shrink: 0;
  transition: all 0.15s;
  white-space: nowrap;
}

.sync__btn:hover:not(:disabled) {
  background: var(--oneimg-bg-hover);
  border-color: var(--oneimg-border-hover);
}

.sync__btn:disabled {
  opacity: 0.6;
  cursor: not-allowed;
}

.sync__btn--loading {
  background: var(--oneimg-bg-blue);
  border-color: var(--oneimg-accent-border);
  color: var(--oneimg-accent);
}

.sync__btn-spinner {
  width: 14px;
  height: 14px;
  animation: sync-spin 0.75s linear infinite;
}

@keyframes sync-spin {
  to { transform: rotate(360deg); }
}

/* ── 错误提示 ── */
.sync__error {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 14px;
  background: var(--oneimg-bg-error);
  border: 1px solid var(--oneimg-border-error);
  color: var(--oneimg-text-red);
  font-size: 13px;
  line-height: 1.5;
}

.sync__error span {
  flex: 1;
}

.sync__error-close {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 22px;
  height: 22px;
  border: none;
  border-radius: 4px;
  background: none;
  color: var(--oneimg-text-red);
  cursor: pointer;
  opacity: 0.5;
  transition: opacity 0.15s;
  flex-shrink: 0;
}

.sync__error-close:hover {
  opacity: 1;
}

/* ── 日志区域 ── */
.sync__log {
  overflow: hidden;
}

.sync__log-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 10px 16px;
  background: var(--oneimg-bg-card);
  border-bottom: 1px solid var(--oneimg-border-light);
}

.sync__log-label {
  font-size: 13px;
  font-weight: 500;
  color: var(--oneimg-text-secondary);
}

.sync__log-badge {
  font-size: 11px;
  font-weight: 500;
  padding: 2px 8px;
  border-radius: 9999px;
}

.sync__log-badge--idle {
  background: var(--oneimg-bg-idle);
  color: var(--oneimg-text-idle);
}

.sync__log-badge--running {
  background: var(--oneimg-bg-blue);
  color: var(--oneimg-accent);
}

.sync__log-badge--done {
  background: var(--oneimg-bg-done);
  color: var(--oneimg-text-green);
}

.sync__log-badge--failed {
  background: var(--oneimg-bg-error);
  color: var(--oneimg-text-red);
}

.sync__log-body {
  margin: 0;
  padding: 14px 16px;
  font-size: 12px;
  font-family: 'SF Mono', 'Monaco', 'Cascadia Code', 'Menlo', 'Consolas', monospace;
  line-height: 1.7;
  max-height: 400px;
  overflow-y: auto;
  white-space: pre-wrap;
  word-break: break-all;
  color: var(--oneimg-text-log);
  background: var(--oneimg-bg-white);
  min-height: 200px;
  scroll-behavior: smooth;
}
</style>
