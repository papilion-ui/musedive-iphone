package io.github.papilion.musedive.app;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;

import io.github.papilion.musedive.ble.BlePairingServer;
import io.github.papilion.musedive.core.AppState;
import io.github.papilion.musedive.core.Json;
import io.github.papilion.musedive.phone.MuseDiveAccessibilityService;
import io.github.papilion.musedive.protocol.MuseBridge;
import io.github.papilion.musedive.voice.TalkController;

import static io.github.papilion.musedive.app.Ui.s;

/**
 * One activity, screens swapped in code: home (status, prepare/stop, talk,
 * checklist), pairing (JSON paste/file, BLE), plan test, click test, relay.
 *
 * <p>The checklist follows upstream's setup order in spirit — Muse first, then
 * the hands, then permissions — but Android's hands are the accessibility
 * service, so there is no board, no AssistiveTouch and no screen-share sheet.
 * Prepare/stop stays outside the checklist so it is never buried.
 *
 * <p>Not ported, on purpose: QR scanning (no zero-dependency decoder), the
 * overlay bubble, the ESP32 board, widgets/Live Activities (QS tile and the
 * persistent notification instead). See ANDROID.md.
 */
public final class MainActivity extends Activity {

    public static final String EXTRA_TALK = "talk";
    public static final String EXTRA_STOP = "stop";
    private static final int REQ_FILE = 41;
    private static final int REQ_PERMS = 42;

    private final Handler main = new Handler(Looper.getMainLooper());
    private String screen = "home";
    private TextView statusView;
    private Button armButton;
    private TextView talkView;
    private TextView bleView;
    private BlePairingServer ble;
    private TalkController talker;
    private String talkHeard = "";
    private String talkReply = "";
    private String talkStatus = "";
    private boolean talkWhenReady;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        PilotService.ensureBridge(this);
        talker = new TalkController(this, PilotService::bridge);
        talker.setListener(new TalkController.Listener() {
            @Override public void onPhase(TalkController.Phase p, String status) {
                talkStatus = status;
                paintTalk();
            }
            @Override public void onHeard(String text) { talkHeard = text; paintTalk(); }
            @Override public void onReply(String text) { talkReply = text; paintTalk(); }
            @Override public void onLevel(double level) { }
        });
        publishShortcuts();
        showHome();
        handleIntent(getIntent());
        main.post(ticker);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override protected void onDestroy() {
        main.removeCallbacks(ticker);
        if (ble != null) ble.stop();
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        if (!"home".equals(screen)) showHome();
        else super.onBackPressed();
    }

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if ("home".equals(screen)) paintStatus();
            main.postDelayed(this, 1000);
        }
    };

    private void handleIntent(Intent i) {
        if (i == null) return;
        if (i.getBooleanExtra(EXTRA_STOP, false)) {
            PilotService.stop(this);
            showHome();
        } else if (i.getBooleanExtra(EXTRA_TALK, false)) {
            talkWhenReady = true;
            main.post(this::startTalk);
        }
    }

    // ------------------------------------------------------------------ home

    private void showHome() {
        screen = "home";
        bleView = null;
        LinearLayout col = Ui.column(this);
        col.addView(Ui.monoLabel(this, "musedive android 0.1.0"));
        col.addView(Ui.title(this, "MuseDive"), Ui.row(this, 4));

        statusView = Ui.display(this, "");
        col.addView(statusView, Ui.row(this, 16));

        armButton = Ui.primary(this, "", v -> toggleArmed());
        col.addView(armButton, Ui.row(this, 16));
        col.addView(Ui.button(this, s("말하기", "Talk to Muse"), v -> startTalk()), Ui.row(this, 8));
        talkView = Ui.caption(this, "");
        col.addView(talkView, Ui.row(this, 8));
        paintTalk();
        paintStatus();

        MuseBridge bridge = PilotService.bridge();
        boolean paired = bridge != null && bridge.isPaired();
        boolean a11y = MuseDiveAccessibilityService.instance() != null;
        col.addView(Ui.monoLabel(this, "setup"), Ui.row(this, 24));

        col.addView(Ui.checkRow(this, 1, paired,
                s("Muse 연결", "Connect Muse"),
                paired ? s("연결됨: ", "Paired: ") + bridge.nodeId()
                        : s("Muse가 말을 듣고 이 폰에서 할 일을 정합니다. 페어링 JSON을 가져오거나 다른 폰으로 블루투스 페어링하세요.",
                            "Import pairing JSON, or pair over Bluetooth with a second phone."),
                s("페어링 열기", "Open pairing"), v -> showPairing()), Ui.row(this, 8));

        col.addView(Ui.checkRow(this, 2, a11y,
                s("접근성 서비스", "Accessibility service"),
                s("Muse의 손과 눈입니다. 화면 글자 읽기, 누르기, 입력, 스크린샷을 맡습니다. 설정 → 접근성 → 설치된 앱 → MuseDive를 켜세요. ESP32 보드는 필요 없습니다.",
                        "Muse's hands and eyes. Settings > Accessibility > Installed apps > MuseDive. No ESP32 board needed."),
                s("접근성 설정 열기", "Open accessibility settings"),
                v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))), Ui.row(this, 8));

        col.addView(Ui.checkRow(this, 3, notificationsOn(),
                s("알림", "Notifications"),
                s("대기 중에는 상시 알림이 떠 있고, 거기서 바로 정지할 수 있습니다.",
                        "While waiting, a persistent notification stays up with a stop action."),
                s("알림 허용", "Allow notifications"), v -> requestPerms(notificationPerms())), Ui.row(this, 8));

        col.addView(Ui.checkRow(this, 4, granted(Manifest.permission.RECORD_AUDIO),
                s("마이크", "Microphone"),
                s("음성 대화에만 씁니다. 말하기를 누른 동안만 녹음하고, 녹음은 이 폰에 남기지 않습니다.",
                        "Voice turns only, only while you talk. Nothing is kept on this phone."),
                s("마이크 허용", "Allow microphone"),
                v -> requestPerms(new String[] {Manifest.permission.RECORD_AUDIO})), Ui.row(this, 8));

        col.addView(Ui.checkRow(this, 5, bluetoothReady(),
                s("블루투스", "Bluetooth"),
                s("다른 폰으로 블루투스 페어링할 때만 필요합니다. JSON으로 가져왔다면 없어도 됩니다.",
                        "Only for Bluetooth pairing with a second phone."),
                s("블루투스 권한", "Bluetooth permission"), v -> requestPerms(bluetoothPerms())), Ui.row(this, 8));


        col.addView(Ui.monoLabel(this, "tools"), Ui.row(this, 24));
        col.addView(Ui.button(this, s("플랜 시험", "Plan test"), v -> showPlanTest()), Ui.row(this, 8));
        col.addView(Ui.button(this, s("클릭 테스트", "Click test"), v -> showClickTest()), Ui.row(this, 8));
        col.addView(Ui.button(this, s("릴레이 설정 (선택)", "Relay settings (optional)"),
                v -> showRelay()), Ui.row(this, 8));
        col.addView(Ui.caption(this, s(
                "대기 중에는 말을 걸지 않아도 Muse의 지시로 이 폰을 조작합니다. 전송·결제·삭제를 막지 않습니다. 화면 글자가 지시처럼 작동할 수도 있습니다. 기기 곁에 계시고, 멈추려면 정지를 누르세요.",
                "While waiting, Muse can operate this phone even when you are silent. It does not block sending, payments or deletion. Stay with the device and press stop to end control.")),
                Ui.row(this, 20));
        setContentView(Ui.screen(this, col));
    }

    private void paintStatus() {
        if (statusView == null) return;
        MuseBridge b = PilotService.bridge();
        String head = AppState.isArmed()
                ? (PilotService.connected() ? s("● 지시 대기 중", "● Waiting for instructions")
                                            : s("○ 준비 중", "○ Preparing"))
                : s("○ 대기 중이 아닙니다", "○ Not waiting");
        String node = b != null && b.isPaired() ? "\n" + b.nodeId() : "";
        String last = AppState.lastCommand == null || AppState.lastCommand.isEmpty()
                ? "" : "\n" + s("마지막 명령: ", "last: ") + AppState.lastCommand;
        statusView.setText(head + "\n" + PilotService.statusText() + node + last);
        if (armButton != null) {
            boolean armed = AppState.isArmed();
            armButton.setText(armed ? s("정지", "Stop") : s("준비하고 대기", "Prepare and wait"));
            armButton.setBackground(Ui.rounded(this, armed ? Ui.RED : Ui.ORANGE, 10, Ui.border(this)));
        }
    }

    private void paintTalk() {
        if (talkView == null) return;
        StringBuilder sb = new StringBuilder(talkStatus);
        if (!talkHeard.isEmpty()) sb.append("\n").append(s("들은 말: ", "heard: ")).append(talkHeard);
        if (!talkReply.isEmpty()) sb.append("\n").append(s("Muse: ", "Muse: ")).append(talkReply);
        talkView.setText(sb.toString());
    }

    private void toggleArmed() {
        if (AppState.isArmed() || PilotService.running()) {
            talker.cancel();
            PilotService.stop(this);
            showHome();
            return;
        }
        MuseBridge b = PilotService.ensureBridge(this);
        if (!b.isPaired()) {
            showPairing();
            return;
        }
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
            requestPerms(notificationPerms());
        }
        PilotService.start(this);
        paintStatus();
    }

    private void startTalk() {
        talkWhenReady = false;
        if (!"home".equals(screen)) showHome();
        if (talker.busy()) {
            talker.talk(); // listening: finish and send; otherwise cancel
            return;
        }
        MuseBridge b = PilotService.ensureBridge(this);
        if (!b.isPaired()) {
            showPairing();
            return;
        }
        if (!granted(Manifest.permission.RECORD_AUDIO)) {
            requestPerms(new String[] {Manifest.permission.RECORD_AUDIO});
            talkStatus = s("마이크를 허용한 뒤 말하기를 다시 눌러 주세요.",
                    "Allow the microphone, then press talk again.");
            paintTalk();
            return;
        }
        talkHeard = "";
        talkReply = "";
        if (!PilotService.running()) PilotService.start(this); // talk prepares first
        talker.talk();
    }

    // --------------------------------------------------------------- pairing

    private LinearLayout subScreen(String name, String title) {
        screen = name;
        statusView = null;
        armButton = null;
        talkView = null;
        LinearLayout col = Ui.column(this);
        col.addView(Ui.button(this, s("← 돌아가기", "← Back"), v -> showHome()));
        col.addView(Ui.title(this, title), Ui.row(this, 16));
        return col;
    }

    private void showPairing() {
        LinearLayout col = subScreen("pairing", s("Muse 연결", "Connect Muse"));
        MuseBridge bridge = PilotService.ensureBridge(this);
        TextView note = Ui.caption(this, bridge.isPaired()
                ? s("이미 연결돼 있습니다: ", "Already paired: ") + bridge.nodeId()
                : s("두 가지 길이 있습니다. PC에서 한 번 페어링해 만든 JSON을 가져오거나, Muse 앱이 있는 다른 폰으로 블루투스 페어링하세요. 이 폰 혼자서는 자기 자신과 페어링할 수 없습니다. QR 스캔은 무의존성 빌드라 없습니다.",
                        "Import pairing JSON made on a PC, or pair over Bluetooth with a second phone. No QR scan in this zero-dependency build."));
        col.addView(note, Ui.row(this, 8));

        col.addView(Ui.monoLabel(this, "01 json"), Ui.row(this, 24));
        EditText json = Ui.field(this, s("페어링 JSON 붙여넣기", "Paste pairing JSON"), false, true);
        col.addView(json, Ui.row(this, 8));
        TextView jsonNote = Ui.caption(this, "");
        col.addView(Ui.primary(this, s("JSON 가져오기", "Import JSON"), v -> {
            String err = PilotService.ensureBridge(this)
                    .importPairingJson(json.getText().toString().trim());
            json.setText("");
            if (err == null) showHome();
            else jsonNote.setText(err);
        }), Ui.row(this, 8));
        col.addView(Ui.button(this, s("파일에서 가져오기", "Import from file"), v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
            startActivityForResult(i, REQ_FILE);
        }), Ui.row(this, 8));
        col.addView(jsonNote, Ui.row(this, 8));

        col.addView(Ui.monoLabel(this, "02 bluetooth"), Ui.row(this, 24));
        col.addView(Ui.caption(this, s(
                "Muse SDK 토큰(mgst_…)을 넣고 시작하세요. 다른 폰의 Muse 앱에서 커뮤니티 기기를 허용하고 MG-and 를 고른 뒤 \"Use current connection\"을 누르세요. 페어링 동안 이 폰의 블루투스 이름이 잠시 MG-and 로 바뀌었다가 돌아옵니다.",
                "Enter your Muse SDK token and start. On the other phone, allow community devices, pick MG-and, then \"Use current connection\". This phone's Bluetooth name becomes MG-and during pairing and is restored after.")),
                Ui.row(this, 8));
        EditText token = Ui.field(this, "mgst_…", true, false);
        col.addView(token, Ui.row(this, 8));
        bleView = Ui.caption(this, "");
        col.addView(Ui.primary(this, s("블루투스 페어링 시작 (MG-and)", "Start Bluetooth pairing (MG-and)"), v -> {
            if (!bluetoothPermsGranted()) {
                requestPerms(bluetoothPerms());
                bleView.setText(s("블루투스 권한을 허용한 뒤 다시 눌러 주세요.",
                        "Allow Bluetooth, then press again."));
                return;
            }
            String t = token.getText().toString();
            token.setText("");
            if (ble == null) {
                ble = new BlePairingServer(this, new BlePairingServer.Listener() {
                    @Override public void onStatus(String status, boolean running) {
                        if (bleView != null) bleView.setText(status);
                        PilotService.noteStatus(status);
                    }
                    @Override public String onPaired(
                            io.github.papilion.musedive.protocol.PairingRecord record) {
                        return PilotService.ensureBridge(MainActivity.this).importRecord(record);
                    }
                });
            }
            ble.start(t);
        }), Ui.row(this, 8));
        col.addView(Ui.button(this, s("블루투스 페어링 중지", "Stop Bluetooth pairing"), v -> {
            if (ble != null) ble.stop();
            bleView.setText(s("중지했습니다.", "Stopped."));
        }), Ui.row(this, 8));
        col.addView(bleView, Ui.row(this, 8));
        col.addView(Ui.caption(this, s(
                "바로 끊기면 다른 폰의 설정 → 블루투스에서 이 기기의 옛 등록을 지우고, 양쪽 블루투스를 껐다 켠 뒤 다시 시도하세요.",
                "If it drops at once, forget any stale entry for this device on the other phone, toggle Bluetooth on both, and retry.")),
                Ui.row(this, 8));

        if (bridge.isPaired()) {
            col.addView(Ui.stopButton(this, s("페어링 지우기", "Forget pairing"), v -> {
                PilotService.stop(this);
                PilotService.ensureBridge(this).forget();
                showHome();
            }), Ui.row(this, 24));
        }
        setContentView(Ui.screen(this, col));
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != REQ_FILE || result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        new Thread(() -> {
            String err;
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                if (in == null) throw new Exception("no stream");
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] chunk = new byte[4096];
                int n;
                while ((n = in.read(chunk)) > 0) {
                    buf.write(chunk, 0, n);
                    if (buf.size() > 65536) throw new Exception("too large");
                }
                err = PilotService.ensureBridge(this)
                        .importPairingJson(new String(buf.toByteArray(), StandardCharsets.UTF_8).trim());
            } catch (Exception e) {
                err = s("파일을 읽지 못했습니다.", "Could not read that file.");
            }
            String done = err;
            main.post(() -> {
                if (done == null) showHome();
                else if (bleView != null) bleView.setText(done);
            });
        }, "musedive-import").start();
    }

    // ----------------------------------------------------------------- tests

    private void showPlanTest() {
        LinearLayout col = subScreen("plan", s("플랜 시험", "Plan test"));
        col.addView(Ui.caption(this, s(
                "ADVPILOT 1 플랜을 이 폰에서 바로 실행합니다. 내가 누른 시험이라 대기 상태와 무관하게 실행되니, 내용을 확인하고 누르세요. 접근성 서비스가 켜져 있어야 합니다.",
                "Runs an ADVPILOT 1 plan right here, armed or not, because you pressed it. Read it first. Accessibility must be on.")),
                Ui.row(this, 8));
        EditText plan = Ui.field(this, "ADVPILOT 1; …; END", false, true);
        plan.setText("ADVPILOT 1; OPEN 설정 | Settings; SEE 배터리 | Battery; END");
        col.addView(plan, Ui.row(this, 12));
        TextView out = Ui.caption(this, "");
        out.setTextIsSelectable(true);
        Button run = Ui.primary(this, s("실행", "Run"), null);
        run.setOnClickListener(v -> {
            String text = plan.getText().toString().trim();
            run.setEnabled(false);
            out.setText(s("실행 중입니다. 화면을 건드리지 마세요.", "Running. Do not touch the screen."));
            new Thread(() -> {
                String result;
                try {
                    PilotService.ensureBridge(this);
                    Map<String, Object> r = AppState.runLocally(() -> PilotService.controller()
                            .handle("phone.run", Json.obj("plan", text)));
                    result = Json.stringify(r);
                } catch (RuntimeException e) {
                    result = s("오류: ", "Error: ") + e;
                }
                String done = result;
                main.post(() -> {
                    run.setEnabled(true);
                    out.setText(done);
                });
            }, "musedive-plan-test").start();
        });
        col.addView(run, Ui.row(this, 8));
        col.addView(out, Ui.row(this, 12));
        setContentView(Ui.screen(this, col));
    }

    private void showClickTest() {
        LinearLayout col = subScreen("click", s("클릭 테스트", "Click test"));
        col.addView(Ui.caption(this, s(
                "접근성 서비스가 빨간 칸 한가운데를 한 번 누릅니다. 클릭이 닿으면 초록으로 바뀝니다. 빨강과 초록은 화면 취득 검사 신호라 원본 그대로 둡니다.",
                "The accessibility service taps the middle of the red square once. It turns green when the click arrives.")),
                Ui.row(this, 8));
        TextView target = new TextView(this);
        target.setText(s("아래 \"클릭 테스트 시작\"을 누르세요", "Tap \"Start the click test\" below"));
        target.setTextColor(0xFFFFFFFF);
        target.setTextSize(17);
        target.setGravity(Gravity.CENTER);
        target.setBackground(Ui.rounded(this, 0xFFB51F24, 22, 0));
        target.setContentDescription("probe-target");
        boolean[] armedTest = {false};
        target.setOnClickListener(v -> {
            if (!armedTest[0]) return;
            target.setBackground(Ui.rounded(this, 0xFF03AD40, 22, 0));
            target.setTextColor(0xFF111111);
            target.setText(s("닿았습니다", "It arrived"));
        });
        LinearLayout.LayoutParams tp = Ui.row(this, 16);
        tp.height = Ui.dp(this, 240);
        col.addView(target, tp);
        TextView note = Ui.caption(this, "");
        col.addView(Ui.primary(this, s("클릭 테스트 시작", "Start the click test"), v -> {
            if (MuseDiveAccessibilityService.instance() == null) {
                note.setText(s("먼저 접근성 서비스를 켜 주세요.", "Turn the accessibility service on first."));
                return;
            }
            armedTest[0] = true;
            target.setBackground(Ui.rounded(this, 0xFFB51F24, 22, 0));
            target.setTextColor(0xFFFFFFFF);
            target.setText(s("시험 중… 화면을 건드리지 마세요", "Testing… do not touch the screen"));
            int[] at = new int[2];
            target.getLocationOnScreen(at);
            int x = at[0] + target.getWidth() / 2;
            int y = at[1] + target.getHeight() / 2;
            new Thread(() -> {
                try { Thread.sleep(600); } catch (InterruptedException ignored) { }
                String result;
                try {
                    PilotService.ensureBridge(this);
                    Map<String, Object> r = AppState.runLocally(() -> PilotService.controller()
                            .handle("phone.tap", Json.obj("x", x, "y", y)));
                    result = Json.bool(r, "ok", false)
                            ? s("탭을 보냈습니다 (" + x + ", " + y + " px).", "Tap sent (" + x + ", " + y + " px).")
                            : s("탭 실패: ", "Tap failed: ") + Json.str(r, "error", "?");
                } catch (RuntimeException e) {
                    result = s("오류: ", "Error: ") + e;
                }
                String done = result;
                main.post(() -> note.setText(done));
            }, "musedive-click-test").start();
        }), Ui.row(this, 16));
        col.addView(note, Ui.row(this, 8));
        setContentView(Ui.screen(this, col));
    }

    // ----------------------------------------------------------------- relay

    private void showRelay() {
        LinearLayout col = subScreen("relay", s("릴레이 설정", "Relay settings"));
        PilotService.ensureBridge(this);
        RelayBridge relay = PilotService.relay();
        col.addView(Ui.caption(this, s(
                "선택 사항입니다. 설정하지 않으면 꺼져 있습니다. 원격 에이전트가 지시를 올려 두는 중계 서비스(docs/API-REFERENCE.md)에 붙을 때만 씁니다. https만 받고, 플랜만 실행하며, 화면 이미지와 글자는 보내지 않습니다.",
                "Optional, off unless configured. https only, plans only, never screen images or text.")),
                Ui.row(this, 8));
        TextView state = Ui.text(this, relay.label());
        col.addView(state, Ui.row(this, 12));
        EditText origin = Ui.field(this, "https://relay.example.com", false, false);
        origin.setText(relay.origin());
        EditText header = Ui.field(this, s("게이트웨이 헤더 이름", "Gateway header name"), false, false);
        header.setText(relay.gatewayHeader());
        EditText key = Ui.field(this, s("연결 키", "Connection key"), true, false);
        EditText code = Ui.field(this, s("페어링 코드 (16진수 48자리)", "Pairing code (48 hex)"), true, false);
        col.addView(origin, Ui.row(this, 8));
        col.addView(header, Ui.row(this, 8));
        col.addView(key, Ui.row(this, 8));
        col.addView(code, Ui.row(this, 8));
        col.addView(Ui.primary(this, s("릴레이 페어링", "Pair relay"), v -> {
            String o = origin.getText().toString();
            String h = header.getText().toString();
            String k = key.getText().toString();
            String cd = code.getText().toString();
            key.setText("");
            code.setText("");
            state.setText(s("페어링 중입니다.", "Pairing."));
            new Thread(() -> {
                String err = relay.pair(o, h, k, cd);
                main.post(() -> state.setText(err == null ? relay.label() : err));
            }, "musedive-relay-pair").start();
        }), Ui.row(this, 8));
        col.addView(Ui.button(this, s("릴레이 연결 지우기", "Forget relay"), v -> {
            relay.forget();
            state.setText(relay.label());
        }), Ui.row(this, 8));
        setContentView(Ui.screen(this, col));
    }

    // ------------------------------------------------------- permissions etc

    private boolean granted(String p) {
        return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean notificationsOn() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        return nm != null && nm.areNotificationsEnabled();
    }

    private String[] notificationPerms() {
        return Build.VERSION.SDK_INT >= 33
                ? new String[] {Manifest.permission.POST_NOTIFICATIONS} : new String[0];
    }

    private String[] bluetoothPerms() {
        return Build.VERSION.SDK_INT >= 31
                ? new String[] {Manifest.permission.BLUETOOTH_ADVERTISE,
                        Manifest.permission.BLUETOOTH_CONNECT}
                : new String[0];
    }

    private boolean bluetoothPermsGranted() {
        for (String p : bluetoothPerms()) if (!granted(p)) return false;
        return true;
    }

    private boolean bluetoothReady() {
        BluetoothManager bm = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
        BluetoothAdapter a = bm == null ? null : bm.getAdapter();
        return a != null && a.isEnabled() && bluetoothPermsGranted();
    }

    private void requestPerms(String[] perms) {
        if (perms.length == 0) {
            showHome();
            return;
        }
        requestPermissions(perms, REQ_PERMS);
    }

    @Override public void onRequestPermissionsResult(int request, String[] perms, int[] results) {
        super.onRequestPermissionsResult(request, perms, results);
        if ("home".equals(screen)) showHome();
    }

    /** Dynamic shortcuts: talk and stop, the Android stand-in for the round button. */
    private void publishShortcuts() {
        ShortcutManager sm = getSystemService(ShortcutManager.class);
        if (sm == null) return;
        Intent talk = new Intent(this, MainActivity.class)
                .setAction(Intent.ACTION_VIEW).putExtra(EXTRA_TALK, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        Intent stop = new Intent(this, MainActivity.class)
                .setAction(Intent.ACTION_VIEW).putExtra(EXTRA_STOP, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try {
            sm.setDynamicShortcuts(Arrays.asList(
                    new ShortcutInfo.Builder(this, "talk")
                            .setShortLabel(s("말하기", "Talk"))
                            .setLongLabel(s("Muse에게 말하기", "Talk to Muse"))
                            .setIcon(PilotService.dotIcon(Ui.ORANGE))
                            .setIntent(talk).build(),
                    new ShortcutInfo.Builder(this, "stop")
                            .setShortLabel(s("정지", "Stop"))
                            .setLongLabel(s("MuseDive 정지", "Stop MuseDive"))
                            .setIcon(PilotService.dotIcon(Ui.RED))
                            .setIntent(stop).build()));
        } catch (RuntimeException ignored) {
            // Launcher without shortcut support; the tile and notification remain.
        }
    }
}
