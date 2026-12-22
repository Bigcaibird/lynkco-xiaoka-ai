#!/usr/bin/env python3
"""
Apply minimal, exact smali hooks to decoded AIXiaokaGUI.apk:
  1. XKApplication.onCreate -> AiBrainHub.init(this)
  2. SettingWakeupWordEditPresenter.checkSaveCondition -> AiBrainHub.checkWakeupWord(...)
  3. XKSystemLogic.handleWuwOut -> AiBrainHub.onWakeup(wuwWord, micPosition)
  4. XKSystemLogic.handleRecogResult -> AiBrainHub.onAsrText(text, status)
  5. XKPresenterManager.getSpeechMsg -> AiBrainHub.onVrMsg(vrMsg)
  6. XKSystemLogic.handleReadTTSMsg -> AiBrainHub.shouldInterceptStockTts(display, read, ttsType)
  7. XKSystemLogic.handleVrStateChange -> AiBrainHub.shouldHoldVrIdle(state)
"""
import os
import sys


def patch_once(path: str, old: str, new: str, label: str) -> None:
    with open(path, "r", encoding="utf-8") as f:
        src = f.read()
    count = src.count(old)
    if count != 1:
        raise RuntimeError(f"[{label}] Expected exactly 1 match in {path}, found {count}")
    with open(path, "w", encoding="utf-8") as f:
        f.write(src.replace(old, new, 1))
    print(f"  [OK] {label}")


def main() -> None:
    if len(sys.argv) < 2:
        print(f"Usage: {sys.argv[0]} <apktool_decoded_dir> [--avd-no-native]", file=sys.stderr)
        sys.exit(1)
    dec = sys.argv[1]
    avd_no_native = "--avd-no-native" in sys.argv[2:]

    # 1. XKApplication.onCreate -> AiBrainHub.init(this)
    app_smali = os.path.join(dec, "smali/com/ecarx/xiaoka/XKApplication.smali")
    patch_once(
        app_smali,
        "    invoke-direct {p0}, Lcom/ecarx/xiaoka/XKApplication;->avoidCrash()V\n\n    return-void",
        "    invoke-direct {p0}, Lcom/ecarx/xiaoka/XKApplication;->avoidCrash()V\n\n"
        "    invoke-static {p0}, Lcom/cardesk/xiaoka/ai/AiBrainHub;->init(Landroid/content/Context;)V\n\n"
        "    return-void",
        "Hook 0: XKApplication.onCreate",
    )

    # 2. SettingWakeupWordEditPresenter.checkSaveCondition -> relaxed custom WUW validation
    wuw_smali = os.path.join(
        dec, "smali/com/ecarx/magicbook/presenter/SettingWakeupWordEditPresenter.smali"
    )
    patch_once(
        wuw_smali,
        ".method public checkSaveCondition(Landroid/content/Context;ZLjava/lang/String;)Z\n"
        "    .locals 2\n\n"
        "    const/4 v0, 0x0",
        ".method public checkSaveCondition(Landroid/content/Context;ZLjava/lang/String;)Z\n"
        "    .locals 2\n\n"
        "    invoke-static {p1, p2, p3}, Lcom/cardesk/xiaoka/ai/AiBrainHub;->checkWakeupWord(Landroid/content/Context;ZLjava/lang/String;)Z\n\n"
        "    move-result v0\n\n"
        "    return v0\n\n"
        "    const/4 v0, 0x0",
        "Hook 1: SettingWakeupWordEditPresenter.checkSaveCondition",
    )

    sys_smali = os.path.join(dec, "smali/com/ecarx/xiaoka/base/logic/XKSystemLogic.smali")

    # 3. XKSystemLogic.handleWuwOut -> AiBrainHub.onWakeup(wuwWord, micPosition)
    patch_once(
        sys_smali,
        "    invoke-virtual {v0, v1, v2, p1}, Lcom/ecarx/xiaoka/service/voice/ServiceProcessor;->notifyVoiceInfoOnWakeUpMsg(ILjava/lang/String;I)V",
        "    invoke-virtual {v0, v1, v2, p1}, Lcom/ecarx/xiaoka/service/voice/ServiceProcessor;->notifyVoiceInfoOnWakeUpMsg(ILjava/lang/String;I)V\n\n"
        "    invoke-static {v2, p1}, Lcom/cardesk/xiaoka/ai/AiBrainHub;->onWakeup(Ljava/lang/String;I)V",
        "Hook 2: XKSystemLogic.handleWuwOut",
    )

    # 4. XKSystemLogic.handleRecogResult -> AiBrainHub.onAsrText(text, status)
    patch_once(
        sys_smali,
        "    invoke-virtual {v1, p1}, Lcom/ecarx/xiaoka/domain/system/event/XKAsrEvent;->setAsrStatus(I)V\n\n"
        "    .line 996",
        "    invoke-virtual {v1, p1}, Lcom/ecarx/xiaoka/domain/system/event/XKAsrEvent;->setAsrStatus(I)V\n\n"
        "    invoke-static {v0, p1}, Lcom/cardesk/xiaoka/ai/AiBrainHub;->onAsrText(Ljava/lang/String;I)V\n\n"
        "    .line 996",
        "Hook 3: XKSystemLogic.handleRecogResult",
    )

    # 5. XKPresenterManager.getSpeechMsg -> AiBrainHub.shouldSuppressStockSpeechMsg(vrMsg)
    pres_smali = os.path.join(
        dec, "smali_classes2/com/ecarx/xiaoka/base/presenter/XKPresenterManager.smali"
    )
    patch_once(
        pres_smali,
        ".method public getSpeechMsg(Lcom/ecarx/xiaoka/base/protobuf/Speech$VRmsg;)V\n"
        "    .locals 2\n\n"
        "    .line 87",
        ".method public getSpeechMsg(Lcom/ecarx/xiaoka/base/protobuf/Speech$VRmsg;)V\n"
        "    .locals 2\n\n"
        "    invoke-static {p1}, Lcom/cardesk/xiaoka/ai/AiBrainHub;->shouldSuppressStockSpeechMsg(Ljava/lang/Object;)Z\n\n"
        "    move-result v0\n\n"
        "    if-eqz v0, :cond_ai_speech_pass\n\n"
        "    return-void\n\n"
        "    :cond_ai_speech_pass\n\n"
        "    .line 87",
        "Hook 4: XKPresenterManager.getSpeechMsg",
    )

    # 6. XKSystemLogic.handleReadTTSMsg -> AiBrainHub.shouldInterceptStockTts(display, read, ttsType)
    patch_once(
        sys_smali,
        "    invoke-virtual {p1}, Lcom/ecarx/xiaoka/base/protobuf/System$ReadTTS;->getRead()Ljava/lang/String;\n\n"
        "    move-result-object v1\n\n"
        "    .line 601",
        "    invoke-virtual {p1}, Lcom/ecarx/xiaoka/base/protobuf/System$ReadTTS;->getRead()Ljava/lang/String;\n\n"
        "    move-result-object v1\n\n"
        "    invoke-virtual {p1}, Lcom/ecarx/xiaoka/base/protobuf/System$ReadTTS;->getTtstype()Lcom/ecarx/xiaoka/base/protobuf/System$eTTSType;\n\n"
        "    move-result-object v2\n\n"
        "    invoke-virtual {v2}, Lcom/ecarx/xiaoka/base/protobuf/System$eTTSType;->getNumber()I\n\n"
        "    move-result v2\n\n"
        "    invoke-static {v0, v1, v2}, Lcom/cardesk/xiaoka/ai/AiBrainHub;->shouldInterceptStockTts(Ljava/lang/String;Ljava/lang/String;I)Z\n\n"
        "    move-result v2\n\n"
        "    if-eqz v2, :cond_ai_tts_pass\n\n"
        "    return-void\n\n"
        "    :cond_ai_tts_pass\n\n"
        "    .line 601",
        "Hook 5: XKSystemLogic.handleReadTTSMsg",
    )

    # 7. XKSystemLogic.handleVrStateChange -> AiBrainHub.shouldHoldVrIdle(state)
    patch_once(
        sys_smali,
        "    invoke-virtual {p1}, Lcom/ecarx/xiaoka/base/protobuf/System$VRState;->getNumber()I\n\n"
        "    move-result p1\n\n"
        "    const/4 v1, 0x1\n\n"
        "    packed-switch p1, :pswitch_data_0",
        "    invoke-virtual {p1}, Lcom/ecarx/xiaoka/base/protobuf/System$VRState;->getNumber()I\n\n"
        "    move-result p1\n\n"
        "    invoke-static {p1}, Lcom/cardesk/xiaoka/ai/AiBrainHub;->shouldHoldVrIdle(I)Z\n\n"
        "    move-result v1\n\n"
        "    if-eqz v1, :cond_ai_idle_pass\n\n"
        "    return-void\n\n"
        "    :cond_ai_idle_pass\n\n"
        "    const/4 v1, 0x1\n\n"
        "    packed-switch p1, :pswitch_data_0",
        "Hook 6: XKSystemLogic.handleVrStateChange",
    )

    # 8. SettingHomeFragment.onViewCreated -> inject native AI config entry
    setting_smali = os.path.join(
        dec, "smali/com/ecarx/magicbook/ui/SettingHomeFragment.smali"
    )
    patch_once(
        setting_smali,
        "    invoke-super {p0, p1, p2}, Lcom/ecarx/magicbook/ui/MKBaseFragment;->onViewCreated(Landroid/view/View;Landroid/os/Bundle;)V\n\n"
        "    const-string p1, \"com.ecarx.magicbook\"",
        "    invoke-super {p0, p1, p2}, Lcom/ecarx/magicbook/ui/MKBaseFragment;->onViewCreated(Landroid/view/View;Landroid/os/Bundle;)V\n\n"
        "    invoke-static {p1}, Lcom/cardesk/xiaoka/ai/AiBrainHub;->injectSettingsEntry(Landroid/view/View;)V\n\n"
        "    const-string p1, \"com.ecarx.magicbook\"",
        "Hook 7: SettingHomeFragment.onViewCreated (AI settings entry)",
    )

    # 9. Guard null CarAudioManager in SettingManager$3.onServiceConnected (prevents NPE on AVD/variants)
    sm3_smali = os.path.join(
        dec, "smali_classes2/com/ecarx/xiaoka/manager/SettingManager$3.smali"
    )
    patch_once(
        sm3_smali,
        "    invoke-static {p1}, Lcom/ecarx/xiaoka/manager/SettingManager;->access$100(Lcom/ecarx/xiaoka/manager/SettingManager;)Landroid/car/media/CarAudioManager;\n\n"
        "    move-result-object p1",
        "    invoke-static {p1}, Lcom/ecarx/xiaoka/manager/SettingManager;->access$100(Lcom/ecarx/xiaoka/manager/SettingManager;)Landroid/car/media/CarAudioManager;\n\n"
        "    move-result-object p1\n\n"
        "    if-nez p1, :cond_ai_audio_ok\n\n"
        "    return-void\n\n"
        "    :cond_ai_audio_ok",
        "Hook 8: SettingManager$3 null CarAudioManager guard",
    )

    # 10. PcmPlugin.regDataCallback & singleDataCallback -> CloudAsrClient hardware-AEC PCM tap
    pcm_smali = os.path.join(dec, "smali_classes2/com/ecarx/xiaoka/plugin/PcmPlugin.smali")
    patch_once(
        pcm_smali,
        ".method static regDataCallback([B)V\n"
        "    .locals 4\n\n"
        "    .line 105\n"
        "    invoke-virtual {p0}, [B->clone()Ljava/lang/Object;\n\n"
        "    move-result-object p0\n\n"
        "    check-cast p0, [B",
        ".method static regDataCallback([B)V\n"
        "    .locals 4\n\n"
        "    .line 105\n"
        "    invoke-virtual {p0}, [B->clone()Ljava/lang/Object;\n\n"
        "    move-result-object p0\n\n"
        "    check-cast p0, [B\n\n"
        "    invoke-static {p0}, Lcom/cardesk/xiaoka/ai/CloudAsrClient;->onRegPcm([B)V",
        "Hook 9: PcmPlugin.regDataCallback (Cloud ASR PCM tap)",
    )
    patch_once(
        pcm_smali,
        ".method static singleDataCallback([B)V\n"
        "    .locals 4\n\n"
        "    .line 128\n"
        "    invoke-virtual {p0}, [B->clone()Ljava/lang/Object;\n\n"
        "    move-result-object p0\n\n"
        "    check-cast p0, [B",
        ".method static singleDataCallback([B)V\n"
        "    .locals 4\n\n"
        "    .line 128\n"
        "    invoke-virtual {p0}, [B->clone()Ljava/lang/Object;\n\n"
        "    move-result-object p0\n\n"
        "    check-cast p0, [B\n\n"
        "    invoke-static {p0}, Lcom/cardesk/xiaoka/ai/CloudAsrClient;->onSinglePcm([B)V",
        "Hook 10: PcmPlugin.singleDataCallback (Cloud ASR PCM tap)",
    )

    # 11. XKSystemLogic.handleVRwakeupMsg -> AiBrainHub.onVrWakeupStarted()
    patch_once(
        sys_smali,
        ".method public handleVRwakeupMsg(Lcom/ecarx/xiaoka/base/protobuf/System$VRwakeup;)V\n"
        "    .locals 1",
        ".method public handleVRwakeupMsg(Lcom/ecarx/xiaoka/base/protobuf/System$VRwakeup;)V\n"
        "    .locals 1\n\n"
        "    invoke-static {}, Lcom/cardesk/xiaoka/ai/AiBrainHub;->onVrWakeupStarted()V",
        "Hook 11: XKSystemLogic.handleVRwakeupMsg (Cloud ASR start)",
    )

    # 13. XKSystemLogic.sendStartVRMsg -> AiBrainHub.onButtonWakeup(action)
    # Ensures steering-wheel voice button (PTT) wakeup resets per-turn AI state and starts Cloud ASR capture.
    patch_once(
        sys_smali,
        "    .line 1462\n"
        "    :cond_0\n"
        "    invoke-static {}, Landroid/os/SystemClock;->elapsedRealtime()J",
        "    .line 1462\n"
        "    :cond_0\n"
        "    invoke-static {p1}, Lcom/cardesk/xiaoka/ai/AiBrainHub;->onButtonWakeup(I)V\n\n"
        "    invoke-static {}, Landroid/os/SystemClock;->elapsedRealtime()J",
        "Hook 13: XKSystemLogic.sendStartVRMsg (PTT/button wakeup state reset)",
    )

    # Hook 12: XKFlowWindowManager invalid window type (-1) fallback to TYPE_APPLICATION_OVERLAY (2038)
    flow_smali = None
    for d in ("smali", "smali_classes2", "smali_classes3", "smali_classes4"):
        cand = os.path.join(dec, d, "com/ecarx/xiaoka/domain/flow/XKFlowWindowManager.smali")
        if os.path.isfile(cand):
            flow_smali = cand
            break
    if not flow_smali:
        raise RuntimeError("XKFlowWindowManager.smali not found")
    patch_once(
        flow_smali,
        "    invoke-interface {v0, v2}, Lcom/ecarx/xui/adaptapi/policy/IWindowManagerPolicy;->getWindowTypeByCode(Ljava/lang/String;)I\n\n"
        "    move-result v0\n\n"
        "    iput v0, v1, Landroid/view/WindowManager$LayoutParams;->type:I",
        "    invoke-interface {v0, v2}, Lcom/ecarx/xui/adaptapi/policy/IWindowManagerPolicy;->getWindowTypeByCode(Ljava/lang/String;)I\n\n"
        "    move-result v0\n\n"
        "    if-gtz v0, :ai_valid_wtype\n\n"
        "    const/16 v0, 0x7f6\n\n"
        "    :ai_valid_wtype\n"
        "    iput v0, v1, Landroid/view/WindowManager$LayoutParams;->type:I",
        "Hook 12: XKFlowWindowManager windowType <= 0 fallback (2038)",
    )

    if avd_no_native:
        vr_smali = os.path.join(dec, "smali_classes2/com/ecarx/xiaoka/service/voice/VrService.smali")
        patch_once(
            vr_smali,
            ".method public start(Ljava/lang/String;)Z\n"
            "    .locals 2",
            ".method public start(Ljava/lang/String;)Z\n"
            "    .locals 2\n\n"
            "    const/4 v0, 0x1\n\n"
            "    return v0",
            "AVD64-only: VrService.start no-native guard",
        )
        patch_once(
            vr_smali,
            ".method public sendMessageToNative([B)Z\n"
            "    .locals 1",
            ".method public sendMessageToNative([B)Z\n"
            "    .locals 1\n\n"
            "    const/4 v0, 0x1\n\n"
            "    return v0",
            "AVD64-only: VrService.sendMessageToNative no-native guard",
        )


if __name__ == "__main__":
    main()
