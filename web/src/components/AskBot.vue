<script setup lang="ts">
withDefaults(defineProps<{ light?: boolean }>(), { light: false })
const emit = defineEmits<{ open: [] }>()
</script>

<template>
  <view
    class="askbot"
    :class="{ light }"
    hover-class="askbot-press"
    hover-stay-time="90"
    aria-role="button"
    aria-label="打开问答"
    @tap="emit('open')"
  >
    <view class="bubble">click me</view>
    <view class="halo" />
    <view class="body">
      <image class="bot" src="/static/askbot.png" mode="aspectFit" />
    </view>
  </view>
</template>

<style scoped>
.askbot {
  position: fixed;
  right: 12px;
  bottom: calc(14px + env(safe-area-inset-bottom));
  z-index: 8;
  width: 98px;
  height: 102px;
  display: flex;
  align-items: flex-end;
  justify-content: center;
}

.halo {
  position: absolute;
  left: 50%;
  bottom: 6px;
  width: 84px;
  height: 84px;
  margin-left: -42px;
  border-radius: 50%;
  background: radial-gradient(circle, rgba(64, 226, 232, 0.34) 0%, rgba(64, 226, 232, 0.1) 52%, rgba(64, 226, 232, 0) 72%);
  animation: glow 3.8s ease-in-out infinite;
  pointer-events: none;
}

.body {
  position: relative;
  width: 90px;
  height: 90px;
  animation: floaty 3.8s ease-in-out infinite;
  transform-origin: 50% 92%;
}

.bot {
  width: 100%;
  height: 100%;
  display: block;
  opacity: 0.82;
  transition: opacity 160ms ease-out;
}

.askbot-press .body {
  animation-play-state: paused;
}
.askbot-press .bot {
  opacity: 1;
}
.askbot-press .halo {
  opacity: 1;
}

.bubble {
  position: absolute;
  right: 72px;
  top: 6px;
  padding: 6px 11px;
  font-size: 13px;
  font-weight: 500;
  line-height: 1.2;
  color: rgba(9, 38, 45, 0.86);
  background: rgba(255, 255, 255, 0.8);
  border-radius: 12px;
  white-space: nowrap;
  box-shadow: 0 6px 16px rgba(0, 0, 0, 0.18);
  opacity: 0;
  animation: hint 8s ease-in-out infinite;
  pointer-events: none;
}
.bubble::after {
  content: '';
  position: absolute;
  right: -4px;
  top: 12px;
  width: 0;
  height: 0;
  border-top: 4px solid transparent;
  border-bottom: 4px solid transparent;
  border-left: 5px solid rgba(255, 255, 255, 0.8);
}

@keyframes floaty {
  0%,
  100% {
    transform: translateY(0) rotate(-1.5deg);
  }
  50% {
    transform: translateY(-5px) rotate(1.5deg);
  }
}

@keyframes glow {
  0%,
  100% {
    opacity: 0.55;
    transform: scale(0.94);
  }
  50% {
    opacity: 1;
    transform: scale(1.04);
  }
}

@keyframes hint {
  0%,
  8% {
    opacity: 0;
    transform: translateX(6px) scale(0.9);
  }
  14%,
  62% {
    opacity: 1;
    transform: translateX(0) scale(1);
  }
  72%,
  100% {
    opacity: 0;
    transform: translateX(4px) scale(0.94);
  }
}

@media (prefers-reduced-motion: reduce) {
  .body,
  .halo,
  .bubble {
    animation: none;
  }
  .bubble {
    opacity: 1;
  }
}
</style>
