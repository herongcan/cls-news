<script setup lang="ts">
withDefaults(defineProps<{ light?: boolean }>(), { light: false })
const emit = defineEmits<{ open: [] }>()
</script>

<template>
  <view
    class="askbot"
    :class="{ light }"
    hover-class="askbot-press"
    hover-stay-time="80"
    aria-role="button"
    aria-label="打开问答"
    @tap="emit('open')"
  >
    <view class="bubble">问我呀</view>

    <view class="stage">
      <view class="float">
        <view class="antenna"><view class="bulb" /></view>

        <view class="head">
          <view class="gloss" />
          <view class="visor">
            <view class="eye"><view class="pupil" /></view>
            <view class="eye"><view class="pupil" /></view>
          </view>
          <view class="mouth" />
        </view>

        <view class="torso" />
        <view class="arm l" />
        <view class="arm r" />
      </view>
      <view class="shadow" />
    </view>
  </view>
</template>

<style scoped>
.askbot {
  position: fixed;
  right: 14px;
  bottom: calc(16px + env(safe-area-inset-bottom));
  z-index: 8;
  padding: 6px 4px 2px;
  animation: breathe 4.4s ease-in-out infinite;
}

.stage {
  width: 72px;
  height: 80px;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: flex-end;
}

.float {
  position: relative;
  width: 64px;
  height: 72px;
  animation: floaty 3.6s ease-in-out infinite alternate;
}

.antenna {
  position: absolute;
  left: 50%;
  top: 4px;
  width: 2px;
  height: 10px;
  margin-left: -1px;
  border-radius: 1px;
  background: linear-gradient(180deg, #5fe3c6, #2fb9c8);
}

.bulb {
  position: absolute;
  left: 50%;
  top: -6px;
  width: 7px;
  height: 7px;
  margin-left: -3.5px;
  border-radius: 50%;
  background: #7cf2c4;
  box-shadow: 0 0 6px rgba(104, 240, 200, 0.85), 0 0 14px rgba(70, 220, 210, 0.45);
  animation: glow 2.2s ease-in-out infinite;
}

.head {
  position: absolute;
  left: 3px;
  top: 13px;
  width: 58px;
  height: 47px;
  border-radius: 19px;
  background: linear-gradient(155deg, #d9ffb6 0%, #96f0c1 26%, #55e2d0 58%, #2fc6e6 100%);
  box-shadow: inset -3px -4px 8px rgba(8, 70, 84, 0.18), inset 2px 2px 6px rgba(255, 255, 255, 0.55),
    0 6px 14px rgba(20, 180, 190, 0.24);
}

.gloss {
  position: absolute;
  left: 9px;
  top: 4px;
  width: 13px;
  height: 6px;
  border-radius: 50%;
  background: radial-gradient(circle at 30% 40%, rgba(255, 255, 255, 0.9), rgba(255, 255, 255, 0));
  transform: rotate(-16deg);
}

.visor {
  position: absolute;
  left: 7px;
  right: 7px;
  top: 9px;
  height: 23px;
  border-radius: 12px;
  background: linear-gradient(180deg, #123f42 0%, #08262d 100%);
  box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.18);
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 10px;
}

.eye {
  width: 11px;
  height: 11px;
  border-radius: 50%;
  background: #f2fffb;
  display: flex;
  align-items: center;
  justify-content: center;
  animation: blink 5.4s ease-in-out infinite;
}

.pupil {
  width: 5.5px;
  height: 5.5px;
  border-radius: 50%;
  background: #0a2b30;
  margin-top: 1px;
  animation: look 7.2s ease-in-out infinite;
}

.mouth {
  position: absolute;
  left: 50%;
  top: 35px;
  width: 9px;
  height: 3px;
  margin-left: -4.5px;
  border-radius: 0 0 4px 4px;
  background: rgba(255, 255, 255, 0.92);
}

.torso {
  position: absolute;
  left: 19px;
  top: 56px;
  width: 26px;
  height: 16px;
  border-radius: 8px 8px 11px 11px;
  background: linear-gradient(160deg, #8ef0c8 0%, #45d9d6 55%, #28b9dd 100%);
  box-shadow: inset -2px -3px 6px rgba(8, 70, 84, 0.2);
}

.arm {
  position: absolute;
  top: 55px;
  width: 8px;
  height: 16px;
  border-radius: 4px;
  background: linear-gradient(180deg, #a9f5cb, #43cfd4);
}

.arm.r {
  right: 7px;
  transform-origin: 50% 2px;
  transform: rotate(14deg);
}

.arm.l {
  left: 7px;
  transform-origin: 50% 2px;
  animation: wave 2.8s ease-in-out infinite;
}

.shadow {
  width: 34px;
  height: 5px;
  margin-top: 2px;
  border-radius: 50%;
  background: radial-gradient(ellipse at center, rgba(0, 0, 0, 0.34), rgba(0, 0, 0, 0));
  animation: shade 3.6s ease-in-out infinite alternate;
}

.askbot.light .shadow {
  background: radial-gradient(ellipse at center, rgba(60, 55, 45, 0.22), rgba(0, 0, 0, 0));
}

.askbot.light .head,
.askbot.light .torso {
  box-shadow: inset -3px -4px 8px rgba(8, 70, 84, 0.14), inset 2px 2px 6px rgba(255, 255, 255, 0.6),
    0 5px 12px rgba(20, 160, 170, 0.18);
}

.bubble {
  position: absolute;
  right: 58px;
  top: 6px;
  padding: 5px 10px;
  font-size: 12.5px;
  line-height: 1.35;
  white-space: nowrap;
  color: #0c3d3f;
  background: #f4fffa;
  border-radius: 10px 10px 3px 10px;
  box-shadow: 0 4px 12px rgba(0, 0, 0, 0.22);
  opacity: 0;
  transform: translateX(6px) scale(0.85);
  transform-origin: 100% 100%;
  animation: hint 8s ease-in-out infinite;
  pointer-events: none;
}

.bubble::after {
  content: '';
  position: absolute;
  right: -3px;
  bottom: 0;
  width: 7px;
  height: 7px;
  background: #f4fffa;
  border-radius: 0 0 4px 0;
  transform: skewX(-18deg);
}

.askbot-press .stage {
  transform: scale(0.93);
  transition: transform 90ms ease-out;
}

@keyframes floaty {
  from {
    transform: translateY(0) rotate(-1deg);
  }
  to {
    transform: translateY(-6px) rotate(1.5deg);
  }
}

@keyframes shade {
  from {
    transform: scaleX(1);
    opacity: 0.9;
  }
  to {
    transform: scaleX(0.72);
    opacity: 0.5;
  }
}

@keyframes breathe {
  0%,
  100% {
    transform: scale(1);
  }
  50% {
    transform: scale(1.03);
  }
}

@keyframes blink {
  0%,
  91%,
  100% {
    transform: scaleY(1);
  }
  94% {
    transform: scaleY(0.08);
  }
  97% {
    transform: scaleY(1);
  }
}

@keyframes look {
  0%,
  100% {
    transform: translateX(0);
  }
  35% {
    transform: translateX(1px);
  }
  70% {
    transform: translateX(-1px);
  }
}

@keyframes wave {
  0%,
  100% {
    transform: rotate(-8deg);
  }
  25% {
    transform: rotate(-38deg);
  }
  50% {
    transform: rotate(-16deg);
  }
  75% {
    transform: rotate(-34deg);
  }
}

@keyframes glow {
  0%,
  100% {
    opacity: 0.65;
    transform: scale(0.9);
  }
  50% {
    opacity: 1;
    transform: scale(1.1);
  }
}

@keyframes hint {
  0%,
  14% {
    opacity: 0;
    transform: translateX(6px) scale(0.85);
  }
  20% {
    opacity: 1;
    transform: translateX(0) scale(1);
  }
  52% {
    opacity: 1;
    transform: translateX(0) scale(1);
  }
  60%,
  100% {
    opacity: 0;
    transform: translateX(4px) scale(0.9);
  }
}

@media (prefers-reduced-motion: reduce) {
  .askbot,
  .float,
  .eye,
  .pupil,
  .arm.l,
  .bulb,
  .shadow {
    animation: none;
  }
  .bubble {
    animation: none;
    opacity: 1;
    transform: none;
  }
}
</style>
