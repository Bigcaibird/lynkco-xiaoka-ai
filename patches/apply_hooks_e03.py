#!/usr/bin/env python3
"""
Apply minimal, exact smali hooks to decoded E03 GKAIServiceUI.apk (com.ecarx.xiaokagui).
All heavy logic lives in classes2.dex (com.cardesk.xiaoka.ai.*).
"""
import os
import sys


def replace_once(path: str, old: str, new: str, label: str) -> None:
    with open(path, "r", encoding="utf-8") as f:
        src = f.read()
    count = src.count(old)
    if count != 1:
        raise RuntimeError(f"[{label}] expected 1 occurrence in {path}, found {count}")
    with open(path, "w", encoding="utf-8") as f:
        f.write(src.replace(old, new, 1))
    print(f"  [OK] {label}")


def main() -> None:
    if len(sys.argv) < 2:
        print("Usage: apply_hooks_e03.py <decoded_apk_dir>", file=sys.stderr)
        sys.exit(1)

    root = sys.argv[1]
    s = os.path.join(root, "smali")

    # Hook 0: XKApplication.onCreate -> AiBrainHub.init(this)
    replace_once(
        os.path.join(s, "com/ecarx/xiaoka/XKApplication.smali"),
        """    invoke-virtual {v0}, Lcom/ecarx/xiaoka/utils/KeepAliveManager;->initKeepAlive()V

    return-void""",
        """    invoke-virtual {v0}, Lcom/ecarx/xiaoka/utils/KeepAliveManager;->initKeepAlive()V

    invoke-static {p0}, Lcom/cardesk/xiaoka/ai/AiBrainHub;->init(Landroid/content/Context;)V

    return-void""",
        "E03 Hook 0: XKApplication.onCreate -> AiBrainHub.init",
    )

    # Hook 1: EasServiceManager$3.startVrView -> AiBrainHub.onE03Wakeup()
    eas_cb = os.path.join(s, "com/ecarx/xiaoka/EasServiceManager$3.smali")
    replace_once(
        eas_cb,
        """.method public startVrView()V
    .locals 2
    .annotation system Ldalvik/annotation/Throws;
        value = {
            Landroid/os/RemoteException;
        }
    .end annotation

    .line 134""",
        """.method public startVrView()V
    .locals 2
    .annotation system Ldalvik/annotation/Throws;
        value = {
            Landroid/os/RemoteException;
        }
    .end annotation

    invoke-static {}, Lcom/cardesk/xiaoka/ai/AiBrainHub;->onE03Wakeup()V

    .line 134""",
        "E03 Hook 1: EasServiceManager$3.startVrView -> AiBrainHub.onE03Wakeup",
    )

    # Hook 2: EasServiceManager$3.removeVrView -> hold overlay while AI Brain is active
    replace_once(
        eas_cb,
        """.method public removeVrView(I)V
    .locals 3
    .annotation system Ldalvik/annotation/Throws;
        value = {
            Landroid/os/RemoteException;
        }
    .end annotation

    .line 141""",
        """.method public removeVrView(I)V
    .locals 3
    .annotation system Ldalvik/annotation/Throws;
        value = {
            Landroid/os/RemoteException;
        }
    .end annotation

    const/4 v0, 0x0

    invoke-static {v0}, Lcom/cardesk/xiaoka/ai/AiBrainHub;->shouldHoldVrIdle(I)Z

    move-result v0

    if-eqz v0, :ai_allow_remove_vr

    return-void

    :ai_allow_remove_vr
    .line 141""",
        "E03 Hook 2: EasServiceManager$3.removeVrView -> AiBrainHub.shouldHoldVrIdle",
    )

    # Hook 3: EasServiceManager$3.playTts -> intercept stock refusal/fallback TTS
    replace_once(
        eas_cb,
        """.method public playTts(Ljava/lang/String;ZILjava/lang/String;Ljava/lang/String;)V
    .locals 10
    .annotation system Ldalvik/annotation/Throws;
        value = {
            Landroid/os/RemoteException;
        }
    .end annotation

    .line 154""",
        """.method public playTts(Ljava/lang/String;ZILjava/lang/String;Ljava/lang/String;)V
    .locals 10
    .annotation system Ldalvik/annotation/Throws;
        value = {
            Landroid/os/RemoteException;
        }
    .end annotation

    invoke-static {p1, p2}, Lcom/cardesk/xiaoka/ai/AiBrainHub;->shouldInterceptE03Tts(Ljava/lang/String;Z)Z

    move-result v0

    if-eqz v0, :ai_allow_e03_tts

    return-void

    :ai_allow_e03_tts
    .line 154""",
        "E03 Hook 3: EasServiceManager$3.playTts -> AiBrainHub.shouldInterceptE03Tts",
    )

    # Hook 4: EasViewHandler.distributeEvent -> observe AsrEvent/DomainEvent & suppress fallback BaseEvent
    replace_once(
        os.path.join(s, "com/ecarx/xiaoka/action/EasViewHandler.smali"),
        """.method public distributeEvent(Lcom/ecarx/xiaoka/eas/EventParcelable;Z)V
    .locals 5

    .line 59""",
        """.method public distributeEvent(Lcom/ecarx/xiaoka/eas/EventParcelable;Z)V
    .locals 5

    invoke-static {p1}, Lcom/cardesk/xiaoka/ai/AiBrainHub;->onE03EasEvent(Ljava/lang/Object;)Z

    move-result v0

    if-eqz v0, :ai_allow_eas_event

    return-void

    :ai_allow_eas_event
    .line 59""",
        "E03 Hook 4: EasViewHandler.distributeEvent -> AiBrainHub.onE03EasEvent",
    )

    # Hook 5 & 6: PcmPlugin.regDataCallback & singleDataCallback -> CloudAsrClient.onPcmFrame
    pcm_path = os.path.join(s, "com/ecarx/xiaoka/plugin/PcmPlugin.smali")
    replace_once(
        pcm_path,
        """.method static regDataCallback([B)V
    .locals 4

    .line 105""",
        """.method static regDataCallback([B)V
    .locals 4

    invoke-static {p0}, Lcom/cardesk/xiaoka/ai/CloudAsrClient;->onPcmFrame([B)V

    .line 105""",
        "E03 Hook 5: PcmPlugin.regDataCallback -> CloudAsrClient.onPcmFrame",
    )
    replace_once(
        pcm_path,
        """.method static singleDataCallback([B)V
    .locals 4

    .line 128""",
        """.method static singleDataCallback([B)V
    .locals 4

    invoke-static {p0}, Lcom/cardesk/xiaoka/ai/CloudAsrClient;->onPcmFrame([B)V

    .line 128""",
        "E03 Hook 6: PcmPlugin.singleDataCallback -> CloudAsrClient.onPcmFrame",
    )

    print("All 7 E03 hooks applied cleanly.")


if __name__ == "__main__":
    main()
