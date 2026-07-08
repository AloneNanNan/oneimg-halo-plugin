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
          <div class="sync__card-title">一键同步</div>
          <div class="sync__card-desc">将初春图床中的图片同步至 Halo 附件库，已存在的自动跳过</div>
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
const logs = ref('');
const errorMsg = ref('');
const logEl = ref<HTMLElement>();
let pollTimer: ReturnType<typeof setInterval> | null = null;

const statusText = computed(() => {
  if (syncing.value) return '运行中';
  if (done.value) return '已完成';
  return '待执行';
});

const statusClass = computed(() => {
  if (syncing.value) return 'sync__log-badge--running';
  if (done.value) return 'sync__log-badge--done';
  return 'sync__log-badge--idle';
});

async function startSync() {
  syncing.value = true;
  done.value = false;
  logs.value = '';
  errorMsg.value = '';

  try {
    const resp = await fetch('/apis/oneimg.halo.run/v1alpha1/sync/start', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
    });
    if (!resp.ok) throw new Error(`请求失败 (HTTP ${resp.status})`);
    const data = await resp.json();
    const sessionId = data.sessionId;
    if (!sessionId) {
      logs.value = '无法获取同步会话 ID，请检查存储策略配置是否正确。';
      syncing.value = false;
      done.value = true;
      return;
    }

    pollTimer = setInterval(async () => {
      try {
        const logResp = await fetch(
          `/apis/oneimg.halo.run/v1alpha1/sync/logs?sessionId=${encodeURIComponent(sessionId)}`,
        );
        if (!logResp.ok) { logs.value += `\n[轮询失败] HTTP ${logResp.status}`; return; }
        const logData = await logResp.json();
        logs.value = (logData.log as string) || '';
        await nextTick();
        if (logEl.value) logEl.value.scrollTop = logEl.value.scrollHeight;
        if (logData.done) { cleanup(); syncing.value = false; done.value = true; }
      } catch (e) {
        if (!done.value) logs.value += `\n[网络错误] ${e instanceof Error ? e.message : String(e)}`;
      }
    }, 1000);
  } catch (e) {
    errorMsg.value = `同步启动失败: ${e instanceof Error ? e.message : String(e)}`;
    syncing.value = false;
    done.value = true;
  }
}

function cleanup() { if (pollTimer) { clearInterval(pollTimer); pollTimer = null; } }
onUnmounted(cleanup);
</script>

<style scoped>
.sync {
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
  background: #eff6ff;
  color: #3b82f6;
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
  background: #f8fafc;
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
  background: #eff6ff;
  color: #3b82f6;
  flex-shrink: 0;
}

.sync__card-title {
  font-size: 14px;
  font-weight: 600;
  color: #1e293b;
  margin-bottom: 2px;
}

.sync__card-desc {
  font-size: 12px;
  color: #94a3b8;
  line-height: 1.5;
}

/* ── 按钮 ── */
.sync__btn {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 8px 20px;
  border: 1px solid #d1d5db;
  border-radius: 8px;
  background: #fff;
  color: #374151;
  font-size: 13px;
  font-weight: 500;
  cursor: pointer;
  flex-shrink: 0;
  transition: all 0.15s;
  white-space: nowrap;
}

.sync__btn:hover:not(:disabled) {
  background: #f3f4f6;
  border-color: #9ca3af;
}

.sync__btn:disabled {
  opacity: 0.6;
  cursor: not-allowed;
}

.sync__btn--loading {
  background: #eff6ff;
  border-color: #93c5fd;
  color: #3b82f6;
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
  background: #fef2f2;
  border: 1px solid #fecaca;
  color: #dc2626;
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
  color: #dc2626;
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
  background: #f8fafc;
  border-bottom: 1px solid #e2e8f0;
}

.sync__log-label {
  font-size: 13px;
  font-weight: 500;
  color: #475569;
}

.sync__log-badge {
  font-size: 11px;
  font-weight: 500;
  padding: 2px 8px;
  border-radius: 9999px;
}

.sync__log-badge--idle {
  background: #f1f5f9;
  color: #64748b;
}

.sync__log-badge--running {
  background: #eff6ff;
  color: #3b82f6;
}

.sync__log-badge--done {
  background: #f0fdf4;
  color: #16a34a;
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
  color: #334155;
  background: #fff;
  min-height: 200px;
  scroll-behavior: smooth;
}
</style>
