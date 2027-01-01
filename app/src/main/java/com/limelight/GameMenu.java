package com.limelight;

import android.app.AlertDialog;
import android.os.Handler;
import android.os.Looper;

import com.limelight.binding.audio.PadAudioSink;
import com.limelight.binding.input.GameInputDevice;
import com.limelight.binding.input.KeyboardTranslator;
import com.limelight.binding.input.driver.GipController;
import com.limelight.binding.input.driver.PadInfo;
import com.limelight.nvstream.NvConnection;
import com.limelight.nvstream.input.KeyboardPacket;
import com.limelight.utils.DialogChain;
import com.limelight.utils.MenuDialog;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Provide options for ongoing Game Stream.
 * <p>
 * Shown on back action in game activity. While any level of it is up, {@link Game} also shows the
 * controllers' battery levels along the bottom of the screen; the menu is what decides when that
 * label appears and goes away.
 */
public class GameMenu {

    private static final long TEST_GAME_FOCUS_DELAY = 10;
    private static final long KEY_UP_DELAY = 25;

    /**
     * One row of the in-stream menu.
     *
     * @param withGameFocus run the action only once the game Activity has focus back, for actions
     *                      that send input to the host
     */
    public record MenuOption(String label, boolean withGameFocus, Runnable runnable) {

        public MenuOption(String label, Runnable runnable) {
            this(label, false, runnable);
        }
    }

    private final Game game;
    private final NvConnection conn;
    private final GameInputDevice device;

    // One menu is one chain of dialogs; see showMenuDialog for what it settles.
    private final DialogChain chain = new DialogChain();

    // The level that is on screen
    private AlertDialog dialog;

    /** Building the menu shows it immediately; there is no separate show call. */
    public GameMenu(Game game, NvConnection conn, GameInputDevice device) {
        this.game = game;
        this.conn = conn;
        this.device = device;

        showMenu();
    }

    private String getString(int id) {
        return game.getResources().getString(id);
    }

    private static byte getModifier(short key) {
        switch (key) {
            case KeyboardTranslator.VK_LSHIFT:
                return KeyboardPacket.MODIFIER_SHIFT;
            case KeyboardTranslator.VK_LCONTROL:
                return KeyboardPacket.MODIFIER_CTRL;
            case KeyboardTranslator.VK_LMENU:
                return KeyboardPacket.MODIFIER_ALT;
            case KeyboardTranslator.VK_LWIN:
                return KeyboardPacket.MODIFIER_META;

            default:
                return 0;
        }
    }

    /**
     * Presses each key in order, accumulating modifiers as it goes, then releases them in reverse
     * after a short delay. The keys are raw Windows virtual key codes; the wire prefix is applied
     * here so these packets are encoded exactly like the ones the physical keyboard path sends.
     */
    private void sendKeys(short[] keys) {
        final byte[] modifier = {(byte) 0};

        for (short key : keys) {
            conn.sendKeyboardInput(KeyboardTranslator.toWireKeycode(key), KeyboardPacket.KEY_DOWN, modifier[0], (byte) 0);

            // Apply the modifier of the pressed key, e.g. CTRL first issues a CTRL event (without
            // modifier) and then sends the following keys with the CTRL modifier applied
            modifier[0] |= getModifier(key);
        }

        new Handler(Looper.getMainLooper()).postDelayed((() -> {

            for (int pos = keys.length - 1; pos >= 0; pos--) {
                short key = keys[pos];

                // Remove the keys modifier before releasing the key
                modifier[0] &= ~getModifier(key);

                conn.sendKeyboardInput(KeyboardTranslator.toWireKeycode(key), KeyboardPacket.KEY_UP, modifier[0], (byte) 0);
            }
        }), KEY_UP_DELAY);
    }

    private void runWithGameFocus(Runnable runnable) {
        // Ensure that the Game activity is still active (not finished)
        if (game.isFinishing()) {
            return;
        }
        // Check if the game window has focus again, if not try again after delay
        if (!game.hasWindowFocus()) {
            new Handler(Looper.getMainLooper()).postDelayed(() -> runWithGameFocus(runnable), TEST_GAME_FOCUS_DELAY);
            return;
        }
        // Game Activity has focus, run runnable
        runnable.run();
    }

    private void showMenuDialog(String title, MenuOption[] options) {
        showMenuDialog(title, options, null);
    }

    /**
     * Shows one level of the menu.
     *
     * <p>The presentation is {@link MenuDialog}'s, shared with the browse screen's host and app
     * menus so all three look the same. What is added here is {@link MenuOption#withGameFocus},
     * which has no meaning off the stream: an action that sends input to the host has to wait for
     * the Game activity to have focus back, so it is wrapped rather than handed over directly.
     *
     * <p>{@code onBack} reopens the level above, and is what hardware Back runs. Each level is its
     * own dialog with no relationship to the one that opened it, so without this a submenu's Back
     * dropped straight to the stream - further out than the user asked to go. The root passes
     * null, where dismissing really does mean returning to the game.
     *
     * <p>The battery label is shown afresh at every level, so a reading that changed while a
     * submenu was up is picked up on the way back, and hidden only when the whole chain ends.
     * Every dialog's {@code onDismiss} fires, including a parent's after its child has opened, so
     * each one takes a {@link DialogChain} token and only the latest holder hides the label. The
     * controllers are told of the menu's opening and closing at the same moments.
     */
    private void showMenuDialog(String title, MenuOption[] options, Runnable onBack) {
        List<MenuDialog.Option> rows = new ArrayList<>();

        for (MenuOption option : options) {
            Runnable runnable = option.runnable();
            rows.add(new MenuDialog.Option(option.label(),
                    // Cancel has no action at all; it is a row that only dismisses.
                    runnable == null ? null
                            : option.withGameFocus() ? () -> runWithGameFocus(runnable)
                                                     : runnable));
        }

        int token = chain.opened();
        game.onGameMenuShown(this);

        dialog = MenuDialog.show(game, title, 0, rows, onBack, () -> {
            if (chain.closes(token)) {
                game.onGameMenuClosed();
            }
        });
    }

    /** Passes on a key from a pad whose keys Android does not know about. */
    void pressKey(int keyCode) {
        MenuDialog.pressKey(dialog, keyCode);
    }

    /** A pad and the number to show for it, or {@link GameMenuLayout#PAD_UNNUMBERED}. */
    private record NumberedPad(GipController controller, int number) {
    }

    /**
     * The GIP pads, named by the host's player number - see {@link GameMenuLayout#padNumber} for
     * why, and for the two cases that cannot be - and listed in that order, with any pad that has no
     * number yet at the end.
     */
    private List<NumberedPad> numberedPads() {
        List<GipController> controllers = game.getGipControllers();
        List<NumberedPad> pads = new ArrayList<>();

        // Number before sorting: the position fallback is the driver's order, which is this one
        for (int i = 0; i < controllers.size(); i++) {
            pads.add(new NumberedPad(controllers.get(i), GameMenuLayout.padNumber(
                    game.isMultiControllerEnabled(), controllers.get(i).getPlayerNumber(), i + 1)));
        }
        pads.sort(Comparator.comparingInt(pad ->
                pad.number() == GameMenuLayout.PAD_UNNUMBERED ? Integer.MAX_VALUE : pad.number()));

        return pads;
    }

    private String padLabel(NumberedPad pad, String text) {
        return pad.number() == GameMenuLayout.PAD_UNNUMBERED
                ? game.getResources().getString(R.string.game_menu_pad_entry_unnumbered, text)
                : game.getResources().getString(R.string.game_menu_pad_entry, pad.number(), text);
    }

    /**
     * Shows what each pad has said about itself. Above all whether the profile selected on an Elite
     * pad has its vibration turned off, which nothing else on the box or the host would reveal.
     *
     * <p>The profiles were asked for when the level above opened, and have arrived by the time anyone
     * gets here. Selecting a row goes back there, which asks again.
     */
    private void showPadInfoMenu() {
        List<MenuOption> options = new ArrayList<>();

        for (NumberedPad pad : numberedPads()) {
            options.add(new MenuOption(padLabel(pad, describe(pad.controller().getInfo())),
                    this::showControllerMenu));
        }
        options.add(new MenuOption(getString(R.string.game_menu_back), this::showControllerMenu));

        showMenuDialog(getString(R.string.game_menu_pad_info),
                options.toArray(new MenuOption[0]), this::showControllerMenu);
    }

    private String describe(PadInfo info) {
        List<String> parts = new ArrayList<>();

        if (info.firmware() != null) {
            parts.add(game.getResources().getString(
                    R.string.game_menu_pad_info_firmware, info.firmware()));
        }
        if (info.profile() == PadInfo.PROFILE_NONE) {
            parts.add(getString(R.string.game_menu_pad_info_no_profile));
        }
        else if (info.profile() != PadInfo.PROFILE_UNKNOWN) {
            parts.add(game.getResources().getString(
                    R.string.game_menu_pad_info_profile, info.profile()));
        }
        switch (info.vibration()) {
            case OFF -> parts.add(getString(R.string.game_menu_pad_info_vibration_off));
            case PARTLY_OFF -> parts.add(getString(R.string.game_menu_pad_info_vibration_partly_off));
            case ON -> { }
        }

        return parts.isEmpty() ? getString(R.string.game_menu_pad_info_nothing)
                : String.join(", ", parts);
    }

    /**
     * Lists the paired pads with their current audio state, so one can be toggled mid-game.
     *
     * <p>Each entry says what it is now rather than what selecting it would do, and a pad that
     * cannot be enabled because the two-pad limit is reached says so on the row. The cap is a
     * bandwidth budget on a link shared with controller input, so it is worth showing rather
     * than letting a selection quietly do nothing.
     *
     * <p>Pads are in the order of {@link #numberedPads}.
     */
    private void showPadAudioMenu() {
        PadAudioSink sink = game.getPadAudioSink();
        List<MenuOption> options = new ArrayList<>();

        for (NumberedPad pad : numberedPads()) {
            GipController controller = pad.controller();
            boolean enabled = sink.isEnabled(controller);

            /*
             * A pad left streaming by a killed process stutters until its cable is pulled, and
             * nothing sent over GIP or USB clears it - the attempts are tabulated in AUDIO.md.
             * The driver can see the condition before a note is played (the sub-device answers
             * metadata without ever announcing), so the row says what to do about it rather than
             * leaving the stutter to be discovered by ear and blamed on the stream.
             */
            boolean stale = controller.audioNeedsReplug();
            String state;

            if (enabled) {
                state = getString(stale ? R.string.game_menu_pad_audio_on_stale
                                        : R.string.game_menu_pad_audio_on);
            }
            else if (!sink.isSupportedBy(controller)) {
                /*
                 * No audio sub-device has announced. That is almost always an empty headphone
                 * jack rather than a pad without one: [MS-GIPUSB] 1.2 makes sub-devices hot
                 * swappable, so the 3.5 mm audio device appears when a headset is plugged in and
                 * not before. The two cases are indistinguishable from here - both are simply an
                 * absent sub-device - so the wording names the one the user can act on.
                 *
                 * Distinct from the two-pad cap below, and worth saying so rather than blaming
                 * the limit.
                 */
                state = getString(R.string.game_menu_pad_audio_unsupported);
            }
            else if (sink.canEnableMore()) {
                state = getString(stale ? R.string.game_menu_pad_audio_off_stale
                                        : R.string.game_menu_pad_audio_off);
            }
            else {
                state = getString(R.string.game_menu_pad_audio_unavailable);
            }

            options.add(new MenuOption(padLabel(pad, state), () -> game.togglePadAudio(controller)));
        }

        // Only worth offering once a pad is actually taking audio - there is nothing to set the
        // volume of otherwise, and the level applies to whichever pads are on rather than to one.
        if (sink.hasTargets()) {
            options.add(new MenuOption(game.getResources().getString(
                    R.string.game_menu_pad_audio_volume, sink.getVolume()),
                    () -> showPadAudioVolumeMenu()));
        }

        options.add(new MenuOption(getString(R.string.game_menu_back), this::showControllerMenu));

        showMenuDialog(getString(R.string.game_menu_pad_audio),
                options.toArray(new MenuOption[0]), this::showControllerMenu);
    }

    /**
     * Fixed volume steps rather than a slider.
     *
     * <p>This menu is driven by a d-pad from across a room, where a slider means holding a
     * direction and guessing when to stop. Steps are one press each and land on the same value
     * every time, which also makes "put it back where it was" possible.
     *
     * <p>Volume has to exist somewhere in the UI because pad audio bypasses AudioTrack and AAudio
     * entirely, so the TV remote's volume keys do not reach it — see {@link PadAudioSink}.
     */
    private void showPadAudioVolumeMenu() {
        PadAudioSink sink = game.getPadAudioSink();
        int current = sink.getVolume();
        List<MenuOption> options = new ArrayList<>();

        for (int level : new int[]{100, 80, 60, 40, 20}) {
            String label = game.getResources().getString(
                    level == current ? R.string.game_menu_pad_audio_volume_current
                                     : R.string.game_menu_pad_audio_volume_entry, level);

            options.add(new MenuOption(label, () -> game.setPadAudioVolume(level)));
        }

        options.add(new MenuOption(getString(R.string.game_menu_pad_audio_volume_mute),
                () -> game.setPadAudioVolume(0)));
        options.add(new MenuOption(getString(R.string.game_menu_back), this::showPadAudioMenu));

        showMenuDialog(getString(R.string.game_menu_pad_audio_volume_title),
                options.toArray(new MenuOption[0]), this::showPadAudioMenu);
    }

    private void showSpecialKeysMenu() {
        showMenuDialog(getString(R.string.game_menu_send_keys), new MenuOption[]{
                new MenuOption(getString(R.string.game_menu_send_keys_esc),
                        () -> sendKeys(new short[]{KeyboardTranslator.VK_ESCAPE})),
                new MenuOption(getString(R.string.game_menu_send_keys_f11),
                        () -> sendKeys(new short[]{KeyboardTranslator.VK_F11})),
                new MenuOption(getString(R.string.game_menu_send_keys_alt_enter),
                        () -> sendKeys(new short[]{KeyboardTranslator.VK_LMENU, KeyboardTranslator.VK_RETURN})),
                new MenuOption(getString(R.string.game_menu_send_keys_alt_f4),
                        () -> sendKeys(new short[]{KeyboardTranslator.VK_LMENU, KeyboardTranslator.VK_F4})),
                new MenuOption(getString(R.string.game_menu_send_keys_ctrl_v),
                        () -> sendKeys(new short[]{KeyboardTranslator.VK_LCONTROL, KeyboardTranslator.VK_V})),
                new MenuOption(getString(R.string.game_menu_send_keys_ctrl_shift_esc),
                        () -> sendKeys(new short[]{KeyboardTranslator.VK_LCONTROL, KeyboardTranslator.VK_LSHIFT, KeyboardTranslator.VK_ESCAPE})),
                new MenuOption(getString(R.string.game_menu_send_keys_win),
                        () -> sendKeys(new short[]{KeyboardTranslator.VK_LWIN})),
                new MenuOption(getString(R.string.game_menu_send_keys_win_d),
                        () -> sendKeys(new short[]{KeyboardTranslator.VK_LWIN, KeyboardTranslator.VK_D})),
                new MenuOption(getString(R.string.game_menu_send_keys_win_g),
                        () -> sendKeys(new short[]{KeyboardTranslator.VK_LWIN, KeyboardTranslator.VK_G})),
                new MenuOption(getString(R.string.game_menu_send_keys_win_shift_left),
                        () -> sendKeys(new short[]{KeyboardTranslator.VK_LWIN, KeyboardTranslator.VK_LSHIFT, KeyboardTranslator.VK_LEFT})),
                new MenuOption(getString(R.string.game_menu_send_keys_shift_tab),
                        () -> sendKeys(new short[]{KeyboardTranslator.VK_LSHIFT, KeyboardTranslator.VK_TAB})),
                new MenuOption(getString(R.string.game_menu_back), this::showMenu),
        }, this::showMenu);
    }

    /**
     * The session facts {@link GameMenuLayout} decides the menu's shape from.
     *
     * <p>Read afresh each time a level is built rather than cached: a pad can be plugged in, or an
     * adapter claimed, while the menu is open.
     */
    private GameMenuLayout.State layoutState() {
        return new GameMenuLayout.State(
                device != null,
                game.hasXboxWirelessDongle(),
                !game.getGipControllers().isEmpty(),
                game.getPadAudioSink().isFormatSupported());
    }

    /**
     * Builds one level from the rows {@link GameMenuLayout} chose.
     *
     * <p>The mapping is here rather than in GameMenuLayout because every arm of it needs a Context
     * for its label or a Game for its action.
     */
    private MenuOption[] build(List<GameMenuLayout.Row> rows) {
        List<MenuOption> options = new ArrayList<>();

        for (GameMenuLayout.Row row : rows) {
            switch (row) {
                case KEYBOARD -> options.add(new MenuOption(
                        getString(R.string.game_menu_toggle_keyboard), true,
                        () -> game.toggleKeyboard()));
                case SEND_KEYS -> options.add(new MenuOption(
                        getString(R.string.game_menu_send_keys), () -> showSpecialKeysMenu()));
                case CONTROLLERS -> options.add(new MenuOption(
                        getString(R.string.game_menu_controllers), () -> showControllerMenu()));
                case PERF_OVERLAY -> options.add(new MenuOption(
                        getString(R.string.game_menu_toggle_performance_overlay),
                        () -> game.togglePerformanceOverlay()));
                case DISCONNECT -> options.add(new MenuOption(
                        getString(R.string.game_menu_disconnect), () -> game.disconnect()));
                case CANCEL -> options.add(new MenuOption(
                        getString(R.string.game_menu_cancel), null));

                // Supplied by the device itself, because what it offers - the mouse emulation
                // toggle, whose label says which way it will go - is the pad's own state.
                case MOUSE_EMULATION -> options.addAll(device.getGameMenuOptions());

                // Stands in for the adapter's physical pairing button, which is dead on some units.
                case PAIR_XBOX -> options.add(new MenuOption(
                        getString(R.string.game_menu_pair_xbox_controller),
                        () -> game.startDonglePairing()));

                // Not gated on the adapter: a cabled pad has a headphone jack too, and checking for
                // the adapter hid this entirely when the only pad was on a cable.
                case PAD_AUDIO -> options.add(new MenuOption(
                        getString(R.string.game_menu_pad_audio), () -> showPadAudioMenu()));

                case PAD_INFO -> options.add(new MenuOption(
                        getString(R.string.game_menu_pad_info), () -> showPadInfoMenu()));

                case BACK -> options.add(new MenuOption(
                        getString(R.string.game_menu_back), () -> showMenu()));
            }
        }

        return options.toArray(new MenuOption[0]);
    }

    /**
     * The controller options, which are most of what this fork added to the menu.
     *
     * <p>They are a level down rather than at the top because the menu is shown mid-game, where
     * every row is between the user and Disconnect. The row that opens this is not offered at all
     * when none of its contents applies - see {@link GameMenuLayout#hasControllerOptions}.
     */
    private void showControllerMenu() {
        // For showPadInfoMenu(). Off the main thread because it writes to USB.
        List<GipController> pads = game.getGipControllers();
        if (!pads.isEmpty()) {
            new Thread(() -> pads.forEach(GipController::readProfiles)).start();
        }

        showMenuDialog(getString(R.string.game_menu_controllers),
                build(GameMenuLayout.controllerRows(layoutState())), this::showMenu);
    }

    private void showMenu() {
        showMenuDialog(getString(R.string.game_menu_title),
                build(GameMenuLayout.rootRows(layoutState())));
    }
}
