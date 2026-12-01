// 决策·two-toggles / 决策·send-key / 决策·menu-requires-cwd: 用户设置 modal。
// 开关即时写入(updateUserSettings → persist;壳内会再写 SharedPreferences);入口挂 header ⋮,仅有 cwd 时可开菜单。
// 决策·tts-opt-in: TTS 未启用时隐藏相关设置项。
import {
  headerTtsSettingsEl,
  ttsSettingsModalOverlay,
  ttsSettingsModalClose,
  ttsAutoToggle,
  keepAwakeToggle,
  sendKeyEnter,
  sendKeyCtrlEnter,
} from "./dom.js";
import { state, updateUserSettings } from "./state.js";
import { closeAllDropdowns } from "./sidebar.js";
import { syncWakeLock } from "./ttsPlayer.js";

const ttsSettingsFieldset = document.getElementById("ttsSettingsFieldset");

function syncToggleUi() {
  ttsAutoToggle.checked = state.userSettings.autoTts;
  keepAwakeToggle.checked = state.userSettings.keepAwakeWhileTts;
  const sendKey = state.userSettings.sendKey;
  sendKeyEnter.checked = sendKey === "enter";
  sendKeyCtrlEnter.checked = sendKey === "ctrlEnter";
}

/** 决策·tts-opt-in: 由 loadModels 在拿到 ttsEnabled 后调用。 */
export function syncTtsSettingsVisibility() {
  if (ttsSettingsFieldset) {
    ttsSettingsFieldset.hidden = !state.ttsEnabled;
  }
}

export function openTtsSettingsModal() {
  syncToggleUi();
  syncTtsSettingsVisibility();
  ttsSettingsModalOverlay.classList.add("open");
}

export function closeTtsSettingsModal() {
  ttsSettingsModalOverlay.classList.remove("open");
}

headerTtsSettingsEl.addEventListener("click", () => {
  closeAllDropdowns();
  if (state.currentCwd === null) return;
  openTtsSettingsModal();
});

ttsSettingsModalClose.addEventListener("click", closeTtsSettingsModal);
ttsSettingsModalOverlay.addEventListener("click", (e) => {
  if (e.target === ttsSettingsModalOverlay) closeTtsSettingsModal();
});

ttsAutoToggle.addEventListener("change", () => {
  updateUserSettings({ autoTts: ttsAutoToggle.checked });
});

keepAwakeToggle.addEventListener("change", () => {
  updateUserSettings({ keepAwakeWhileTts: keepAwakeToggle.checked });
  // 关掉时立即释放;开着且 AI 在跑或正在朗读则立刻申请。
  syncWakeLock();
});

function onSendKeyChange(value) {
  updateUserSettings({ sendKey: value });
}

sendKeyEnter.addEventListener("change", () => {
  if (sendKeyEnter.checked) onSendKeyChange("enter");
});
sendKeyCtrlEnter.addEventListener("change", () => {
  if (sendKeyCtrlEnter.checked) onSendKeyChange("ctrlEnter");
});
