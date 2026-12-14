package com.malice.terminalcraft.network;

import com.malice.terminalcraft.Config;
import com.malice.terminalcraft.device.DeviceCallContext;
import com.malice.terminalcraft.TerminalCraftMod;
import com.malice.terminalcraft.menu.TerminalMenu;
import com.malice.terminalcraft.menu.DisplayDiagnosticsMenu;
import com.malice.terminalcraft.menu.PlcProgrammingMenu;
import com.malice.terminalcraft.blockentity.ProgrammableLogicControllerBlockEntity;
import com.malice.terminalcraft.plc.PlcProgram;
import com.malice.terminalcraft.shell.BashShell;
import com.malice.terminalcraft.shell.ControlCenterProgram;
import com.malice.terminalcraft.shell.PocketShellComputer;
import com.malice.terminalcraft.shell.ShellComputer;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;

import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Networking for terminal command submission and shell state sync.
 */
public final class ModNetwork {
    private static void syncTurtleViewers(ServerPlayer actor, ShellComputer computer) {
        for (ServerPlayer viewer : actor.server.getPlayerList().getPlayers()) {
            if (viewer.containerMenu instanceof TerminalMenu menu
                    && menu.getShell() == computer.getShell() && menu.stillValid(viewer)) {
                syncShellTo(viewer, computer.getShell());
            }
        }
    }

    private static final String PROTOCOL = "10";
    public static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            new ResourceLocation(TerminalCraftMod.MODID, "main"),
            () -> PROTOCOL,
            PROTOCOL::equals,
            PROTOCOL::equals
    );

    static final int RUN_COMMAND_PACKET_ID = 0;
    static final int SHELL_SYNC_PACKET_ID = 1;
    static final int EDITOR_ACTION_PACKET_ID = 2;
    static final int EDITOR_RESULT_PACKET_ID = 3;
    static final int DISPLAY_CONFIG_PACKET_ID = 4;
    static final int PLC_ACTION_PACKET_ID = 5;
    static final int PLC_RESULT_PACKET_ID = 6;
    static final int CONTROL_CENTER_ACTION_PACKET_ID = 7;
    // Completion requests/responses occupy IDs 8 and 9. Keep monitor configuration on its
    // own ID; reusing 8 makes a terminal Tab request decode as a monitor packet and disconnect
    // the player when the mismatched decoder overruns the payload.
    static final int MONITOR_CONFIG_PACKET_ID = 10;

    private static final int MAX_COMMAND_PACKET_LENGTH = 4096;
    private static final CommandSubmissionGuard COMMAND_GUARD = new CommandSubmissionGuard();
    private static boolean registered;

    private ModNetwork() {}

    public static synchronized void register() {
        if (registered) return;
        RemoteCompletionPackets.register();
        CHANNEL.registerMessage(
                RUN_COMMAND_PACKET_ID,
                RunCommandPacket.class,
                RunCommandPacket::encode,
                RunCommandPacket::decode,
                RunCommandPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_SERVER)
        );
        CHANNEL.registerMessage(
                SHELL_SYNC_PACKET_ID,
                ShellSyncPacket.class,
                ShellSyncPacket::encode,
                ShellSyncPacket::decode,
                ShellSyncPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_CLIENT)
        );
        CHANNEL.registerMessage(
                EDITOR_ACTION_PACKET_ID,
                EditorActionPacket.class,
                EditorActionPacket::encode,
                EditorActionPacket::decode,
                EditorActionPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_SERVER)
        );
        CHANNEL.registerMessage(
                EDITOR_RESULT_PACKET_ID,
                EditorResultPacket.class,
                EditorResultPacket::encode,
                EditorResultPacket::decode,
                EditorResultPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_CLIENT)
        );
        CHANNEL.registerMessage(
                DISPLAY_CONFIG_PACKET_ID,
                DisplayConfigPacket.class,
                DisplayConfigPacket::encode,
                DisplayConfigPacket::decode,
                DisplayConfigPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_SERVER)
        );
        CHANNEL.registerMessage(
                PLC_ACTION_PACKET_ID,
                PlcActionPacket.class,
                PlcActionPacket::encode,
                PlcActionPacket::decode,
                PlcActionPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_SERVER)
        );
        CHANNEL.registerMessage(
                PLC_RESULT_PACKET_ID,
                PlcResultPacket.class,
                PlcResultPacket::encode,
                PlcResultPacket::decode,
                PlcResultPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_CLIENT)
        );
        CHANNEL.registerMessage(
                CONTROL_CENTER_ACTION_PACKET_ID,
                ControlCenterActionPacket.class,
                ControlCenterActionPacket::encode,
                ControlCenterActionPacket::decode,
                ControlCenterActionPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_SERVER)
        );
        CHANNEL.registerMessage(
                MONITOR_CONFIG_PACKET_ID,
                MonitorConfigPacket.class,
                MonitorConfigPacket::encode,
                MonitorConfigPacket::decode,
                MonitorConfigPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_SERVER)
        );
        OperationsProjectPackets.register(CHANNEL);
        registered = true;
    }

    public static void sendCommand(int containerId, String command) {
        CHANNEL.sendToServer(new RunCommandPacket(containerId, command == null ? "" : command));
    }

    public static void sendEditorSave(int containerId, String content, boolean closeAfterSave) {
        CHANNEL.sendToServer(new EditorActionPacket(containerId,
                closeAfterSave ? EditorAction.SAVE_AND_CLOSE : EditorAction.SAVE,
                content == null ? "" : content));
    }

    public static void sendEditorClose(int containerId) {
        CHANNEL.sendToServer(new EditorActionPacket(containerId, EditorAction.CLOSE, ""));
    }

    public static void sendControlCenterAction(int containerId, ControlCenterProgram.Action action) {
        sendControlCenterAction(containerId, action, -1, -1, "");
    }

    public static void sendControlCenterAction(int containerId, ControlCenterProgram.Action action,
                                               int row, int column, String text) {
        CHANNEL.sendToServer(new ControlCenterActionPacket(containerId, action, row, column,
                text == null ? "" : text));
    }

    public static void sendDisplayConfig(int containerId, net.minecraft.core.BlockPos position,
                                         String channel, boolean source) {
        CHANNEL.sendToServer(new DisplayConfigPacket(containerId, position, channel, source));
    }

    public static void sendMonitorConfig(int containerId, net.minecraft.core.BlockPos position,
                                         double textScale, int foreground) {
        CHANNEL.sendToServer(new MonitorConfigPacket(containerId, position, textScale, foreground));
    }

    public static void sendPlcCompile(int containerId, String source) {
        sendPlcAction(containerId, PlcAction.COMPILE, source, -1);
    }

    public static void sendPlcAction(int containerId, PlcAction action) {
        sendPlcAction(containerId, action, "", -1);
    }

    public static void sendPlcSlot(int containerId, PlcAction action, int slot, String source) {
        sendPlcAction(containerId, action, source, slot);
    }

    private static void sendPlcAction(int containerId, PlcAction action, String source, int slot) {
        CHANNEL.sendToServer(new PlcActionPacket(containerId, action, source, slot));
    }

    /** Bounded navigation or text entry for the server-owned device Control Center session. */
    public static final class ControlCenterActionPacket {
        private static final int MAX_TEXT_LENGTH = 4096;
        private final int containerId;
        private final ControlCenterProgram.Action action;
        private final int row;
        private final int column;
        private final String text;

        private ControlCenterActionPacket(int containerId, ControlCenterProgram.Action action,
                                          int row, int column, String text) {
            this.containerId = containerId;
            this.action = action == null ? ControlCenterProgram.Action.REFRESH : action;
            this.row = row;
            this.column = column;
            this.text = text == null ? "" : text;
        }

        public static void encode(ControlCenterActionPacket packet, FriendlyByteBuf buffer) {
            buffer.writeVarInt(packet.containerId);
            buffer.writeEnum(packet.action);
            buffer.writeVarInt(packet.row);
            buffer.writeVarInt(packet.column);
            buffer.writeUtf(packet.text, MAX_TEXT_LENGTH);
        }

        public static ControlCenterActionPacket decode(FriendlyByteBuf buffer) {
            return new ControlCenterActionPacket(buffer.readVarInt(),
                    buffer.readEnum(ControlCenterProgram.Action.class),
                    buffer.readVarInt(), buffer.readVarInt(), buffer.readUtf(MAX_TEXT_LENGTH));
        }

        public static void handle(ControlCenterActionPacket packet,
                                  Supplier<NetworkEvent.Context> contextSupplier) {
            NetworkEvent.Context context = contextSupplier.get();
            context.enqueueWork(() -> {
                ServerPlayer player = context.getSender();
                if (player == null || !(player.containerMenu instanceof TerminalMenu menu)
                        || menu.containerId != packet.containerId || !menu.stillValid(player)) return;
                BashShell shell = menu.getShell();
                if (!shell.isControlCenterActive()) return;
                if (packet.action == ControlCenterProgram.Action.CLICK
                        && (packet.row < 0 || packet.row >= 16
                        || packet.column < 0 || packet.column >= 40)) return;
                CommandSubmissionGuard.Decision decision = COMMAND_GUARD.evaluate(
                        player, player.level().getGameTime(), packet.text, true,
                        MAX_TEXT_LENGTH, Config.maxCommandsPerSecond);
                if (decision != CommandSubmissionGuard.Decision.ACCEPT) return;

                DeviceCallContext deviceContext = DeviceCallContext.player(
                        player.getUUID(), player.getGameProfile().getName(),
                        Set.of(DeviceCallContext.READ, DeviceCallContext.WRITE));
                shell.handleControlCenterAction(packet.action, packet.row, packet.column,
                        packet.text, deviceContext);
                ShellComputer computer = menu.getComputer();
                computer.markShellChanged();
                // Control Center input mode lives inside the shell snapshot. Push every action
                // directly to the player who owns this menu so F2/text-entry/Enter transitions do
                // not depend on placed block-entity update timing (or modpack render/update load).
                syncShellTo(player, shell);
            });
            context.setPacketHandled(true);
        }
    }

    /** Server-side channel edit from the display diagnostics screen. */
    public static final class DisplayConfigPacket {
        private static final int MAX_CHANNEL_LENGTH = 48;
        private final int containerId;
        private final net.minecraft.core.BlockPos position;
        private final String channel;
        private final boolean source;

        private DisplayConfigPacket(int containerId, net.minecraft.core.BlockPos position,
                                    String channel, boolean source) {
            this.containerId = containerId;
            this.position = position;
            this.channel = channel == null ? "" : channel;
            this.source = source;
        }

        public static void encode(DisplayConfigPacket packet, FriendlyByteBuf buffer) {
            buffer.writeVarInt(packet.containerId);
            buffer.writeBlockPos(packet.position);
            buffer.writeUtf(packet.channel, MAX_CHANNEL_LENGTH);
            buffer.writeBoolean(packet.source);
        }

        public static DisplayConfigPacket decode(FriendlyByteBuf buffer) {
            return new DisplayConfigPacket(buffer.readVarInt(), buffer.readBlockPos(),
                    buffer.readUtf(MAX_CHANNEL_LENGTH), buffer.readBoolean());
        }

        public static void handle(DisplayConfigPacket packet, Supplier<NetworkEvent.Context> contextSupplier) {
            NetworkEvent.Context context = contextSupplier.get();
            context.enqueueWork(() -> {
                ServerPlayer player = context.getSender();
                if (player == null || !(player.containerMenu instanceof DisplayDiagnosticsMenu menu)
                        || menu.containerId != packet.containerId || !menu.targetPosition().equals(packet.position)) return;
                menu.configureLink(player, packet.channel, packet.source);
            });
            context.setPacketHandled(true);
        }
    }

    /** Server-authoritative wall appearance edit from a monitor's wrench screen. */
    public static final class MonitorConfigPacket {
        private final int containerId;
        private final net.minecraft.core.BlockPos position;
        private final double textScale;
        private final int foreground;

        private MonitorConfigPacket(int containerId, net.minecraft.core.BlockPos position,
                                    double textScale, int foreground) {
            this.containerId = containerId;
            this.position = position;
            this.textScale = textScale;
            this.foreground = foreground;
        }

        public static void encode(MonitorConfigPacket packet, FriendlyByteBuf buffer) {
            buffer.writeVarInt(packet.containerId);
            buffer.writeBlockPos(packet.position);
            buffer.writeDouble(packet.textScale);
            buffer.writeInt(packet.foreground);
        }

        public static MonitorConfigPacket decode(FriendlyByteBuf buffer) {
            return new MonitorConfigPacket(buffer.readVarInt(), buffer.readBlockPos(),
                    buffer.readDouble(), buffer.readInt());
        }

        public static void handle(MonitorConfigPacket packet,
                                  Supplier<NetworkEvent.Context> contextSupplier) {
            NetworkEvent.Context context = contextSupplier.get();
            context.enqueueWork(() -> {
                ServerPlayer player = context.getSender();
                if (player == null || !(player.containerMenu instanceof DisplayDiagnosticsMenu menu)
                        || menu.containerId != packet.containerId
                        || !menu.targetPosition().equals(packet.position)) return;
                menu.configureMonitor(player, packet.textScale, packet.foreground);
            });
            context.setPacketHandled(true);
        }
    }

    public enum PlcAction { COMPILE, RUN, STOP, RESET, SAVE_SLOT, LOAD_SLOT, CLEAR_SLOT, ACK_ALARM }

    /** Server-authoritative PLC programming and commissioning action. */
    public static final class PlcActionPacket {
        private static final int MAX_SOURCE_LENGTH = PlcProgram.MAX_SOURCE_CHARS;
        private final int containerId;
        private final PlcAction action;
        private final String source;
        private final int slot;

        private PlcActionPacket(int containerId, PlcAction action, String source, int slot) {
            this.containerId = containerId;
            this.action = action == null ? PlcAction.COMPILE : action;
            this.source = source == null ? "" : source;
            this.slot = slot;
        }

        public static void encode(PlcActionPacket packet, FriendlyByteBuf buffer) {
            buffer.writeVarInt(packet.containerId);
            buffer.writeEnum(packet.action);
            buffer.writeUtf(packet.source, MAX_SOURCE_LENGTH);
            buffer.writeVarInt(packet.slot);
        }

        public static PlcActionPacket decode(FriendlyByteBuf buffer) {
            return new PlcActionPacket(buffer.readVarInt(), buffer.readEnum(PlcAction.class),
                    buffer.readUtf(MAX_SOURCE_LENGTH), buffer.readVarInt());
        }

        public static void handle(PlcActionPacket packet, Supplier<NetworkEvent.Context> contextSupplier) {
            NetworkEvent.Context context = contextSupplier.get();
            context.enqueueWork(() -> {
                ServerPlayer player = context.getSender();
                if (player == null || !(player.containerMenu instanceof PlcProgrammingMenu menu)
                        || menu.containerId != packet.containerId || !menu.stillValid(player)) return;
                if (!(player.level().getBlockEntity(menu.targetPosition())
                        instanceof ProgrammableLogicControllerBlockEntity plc)) return;
                if (!plc.canControl(player)) {
                    sendPlcResult(player, menu.containerId, false,
                            "PLC is owned by another operator", plc.programSource());
                    return;
                }
                boolean success;
                String message;
                switch (packet.action) {
                    case COMPILE -> {
                        success = plc.loadProgram(packet.source);
                        message = success ? "Program compiled and loaded" : plc.compileError();
                    }
                    case RUN -> {
                        plc.start();
                        success = plc.compileError().isEmpty() && plc.isRunning();
                        if (success) message = "Controller running";
                        else if (!plc.compileError().isEmpty()) message = plc.compileError();
                        else if (!plc.controllerFault().isEmpty()) {
                            message = "Reset required: " + plc.controllerFault();
                        } else if (plc.programSource().isBlank()) message = "No program is loaded";
                        else message = "Program contains no executable PLC instructions";
                    }
                    case STOP -> { plc.stop(); success = true; message = "Controller stopped"; }
                    case RESET -> { plc.resetController(); success = true; message = "Controller reset"; }
                    case ACK_ALARM -> { plc.acknowledgeAlarm(); success = true; message = "Alarm acknowledged"; }
                    case SAVE_SLOT -> {
                        success = validSlot(packet.slot) && plc.loadProgram(packet.source)
                                && plc.saveProgramSlot(packet.slot);
                        message = success ? "Saved program slot " + packet.slot : plc.compileError();
                    }
                    case LOAD_SLOT -> {
                        success = validSlot(packet.slot) && plc.loadProgramSlot(packet.slot);
                        message = success ? "Loaded program slot " + packet.slot : "Program slot is empty";
                    }
                    case CLEAR_SLOT -> {
                        success = validSlot(packet.slot) && plc.clearProgramSlot(packet.slot);
                        message = success ? "Cleared program slot " + packet.slot : "Invalid program slot";
                    }
                    default -> { success = false; message = "Unknown PLC action"; }
                }
                plc.getLevel().sendBlockUpdated(plc.getBlockPos(), plc.getBlockState(), plc.getBlockState(), 3);
                sendPlcResult(player, menu.containerId, success,
                        message == null || message.isBlank() ? "PLC action failed" : message,
                        plc.programSource());
            });
            context.setPacketHandled(true);
        }

        private static boolean validSlot(int slot) { return slot >= 0 && slot <= 3; }
    }

    private static void sendPlcResult(ServerPlayer player, int containerId, boolean success,
                                      String message, String source) {
        CHANNEL.send(PacketDistributor.PLAYER.with(() -> player),
                new PlcResultPacket(containerId, success, message, source));
    }

    public static final class PlcResultPacket {
        private final int containerId;
        private final boolean success;
        private final String message;
        private final String source;

        private PlcResultPacket(int containerId, boolean success, String message, String source) {
            this.containerId = containerId;
            this.success = success;
            this.message = message == null ? "" : message;
            this.source = source == null ? "" : source;
        }

        public static void encode(PlcResultPacket packet, FriendlyByteBuf buffer) {
            buffer.writeVarInt(packet.containerId);
            buffer.writeBoolean(packet.success);
            buffer.writeUtf(packet.message, 512);
            buffer.writeUtf(packet.source, PlcProgram.MAX_SOURCE_CHARS);
        }

        public static PlcResultPacket decode(FriendlyByteBuf buffer) {
            return new PlcResultPacket(buffer.readVarInt(), buffer.readBoolean(), buffer.readUtf(512),
                    buffer.readUtf(PlcProgram.MAX_SOURCE_CHARS));
        }

        public static void handle(PlcResultPacket packet, Supplier<NetworkEvent.Context> contextSupplier) {
            NetworkEvent.Context context = contextSupplier.get();
            context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                    () -> () -> com.malice.terminalcraft.client.PlcProgrammingScreen.applyResult(
                            packet.containerId, packet.success, packet.message, packet.source)));
            context.setPacketHandled(true);
        }
    }

    public static boolean syncShellTo(ServerPlayer player, BashShell shell) {
        CompoundTag snapshot = shell.saveClientView();
        if (!ShellSyncPolicy.isAdmissible(snapshot)) return false;
        CHANNEL.send(PacketDistributor.PLAYER.with(() -> player),
                new ShellSyncPacket(player.containerMenu.containerId, snapshot));
        return true;
    }

    public static final class RunCommandPacket {
        private final int containerId;
        private final String command;

        public RunCommandPacket(int containerId, String command) {
            this.containerId = containerId;
            this.command = command;
        }

        public static void encode(RunCommandPacket pkt, FriendlyByteBuf buf) {
            buf.writeVarInt(pkt.containerId);
            buf.writeUtf(pkt.command, MAX_COMMAND_PACKET_LENGTH);
        }

        public static RunCommandPacket decode(FriendlyByteBuf buf) {
            return new RunCommandPacket(buf.readVarInt(), buf.readUtf(MAX_COMMAND_PACKET_LENGTH));
        }

        public static void handle(RunCommandPacket pkt, Supplier<NetworkEvent.Context> ctxSupplier) {
            NetworkEvent.Context ctx = ctxSupplier.get();
            ctx.enqueueWork(() -> {
                ServerPlayer player = ctx.getSender();
                if (player == null) {
                    return;
                }
                if (!(player.containerMenu instanceof TerminalMenu menu)
                        || menu.containerId != pkt.containerId) {
                    return;
                }

                CommandSubmissionGuard.Decision decision = COMMAND_GUARD.evaluate(
                        player,
                        player.level().getGameTime(),
                        pkt.command,
                        menu.stillValid(player),
                        Config.maxCommandLength,
                        Config.maxCommandsPerSecond
                );
                if (decision != CommandSubmissionGuard.Decision.ACCEPT) {
                    return;
                }

                DeviceCallContext deviceContext = DeviceCallContext.player(
                        player.getUUID(), player.getGameProfile().getName(),
                        Set.of(DeviceCallContext.READ, DeviceCallContext.WRITE));
                menu.submitCommand(pkt.command, deviceContext);
                ShellComputer computer = menu.getComputer();
                if (computer instanceof com.malice.terminalcraft.blockentity.TurtleBlockEntity) {
                    syncTurtleViewers(player, computer);
                } else if (computer instanceof PocketShellComputer
                        || computer.getShell().isControlCenterActive()) {
                    // Pocket files live in world data; push only the bounded shell view to its GUI.
                    // A newly-opened Control Center also needs an immediate authoritative snapshot.
                    syncShellTo(player, computer.getShell());
                } else if (computer.getLevel() != null) {
                    computer.getLevel().sendBlockUpdated(
                            computer.getBlockPos(),
                            computer.getBlockState(),
                            computer.getBlockState(),
                            3
                    );
                }
            });
            ctx.setPacketHandled(true);
        }
    }

    private enum EditorAction { SAVE, SAVE_AND_CLOSE, CLOSE }

    /** Server-authoritative mutation of the GUI editor session bound to the open menu. */
    public static final class EditorActionPacket {
        private static final int MAX_EDITOR_PACKET_LENGTH = 64 * 1024;
        private final int containerId;
        private final EditorAction action;
        private final String content;

        private EditorActionPacket(int containerId, EditorAction action, String content) {
            this.containerId = containerId;
            this.action = action;
            this.content = content;
        }

        public static void encode(EditorActionPacket packet, FriendlyByteBuf buffer) {
            buffer.writeVarInt(packet.containerId);
            buffer.writeEnum(packet.action);
            buffer.writeUtf(packet.content, MAX_EDITOR_PACKET_LENGTH);
        }

        public static EditorActionPacket decode(FriendlyByteBuf buffer) {
            return new EditorActionPacket(buffer.readVarInt(), buffer.readEnum(EditorAction.class),
                    buffer.readUtf(MAX_EDITOR_PACKET_LENGTH));
        }

        public static void handle(EditorActionPacket packet, Supplier<NetworkEvent.Context> contextSupplier) {
            NetworkEvent.Context context = contextSupplier.get();
            context.enqueueWork(() -> {
                ServerPlayer player = context.getSender();
                if (player == null || !(player.containerMenu instanceof TerminalMenu menu)
                        || menu.containerId != packet.containerId) return;
                BashShell shell = menu.getShell();
                CommandSubmissionGuard.Decision decision = COMMAND_GUARD.evaluateEditor(
                        player, player.level().getGameTime(), packet.content,
                        menu.stillValid(player), shell.isEditorActive(),
                        packet.action == EditorAction.CLOSE, MAX_EDITOR_PACKET_LENGTH,
                        Config.maxCommandsPerSecond);
                if (decision != CommandSubmissionGuard.Decision.ACCEPT) {
                    CHANNEL.send(PacketDistributor.PLAYER.with(() -> player),
                            new EditorResultPacket(menu.containerId, false, false,
                                    decision == CommandSubmissionGuard.Decision.RATE_LIMITED
                                            ? "Rate limited; retry shortly" : "Editor request rejected"));
                    return;
                }
                boolean success;
                if (packet.action == EditorAction.CLOSE) success = shell.closeEditorFromGui();
                else success = shell.saveEditorFromGui(packet.content, packet.action == EditorAction.SAVE_AND_CLOSE);
                boolean closed = success && packet.action != EditorAction.SAVE;
                String resultMessage = success
                        ? (packet.action == EditorAction.CLOSE ? "Changes discarded" : "Saved")
                        : (packet.action == EditorAction.CLOSE ? "Could not close editor"
                        : shell.isEditorRecoveryRequired() ? "Incomplete restored buffer: copy text, then discard and reopen"
                        : "Save failed");
                CHANNEL.send(PacketDistributor.PLAYER.with(() -> player),
                        new EditorResultPacket(menu.containerId, success, closed, resultMessage));
                if (!success) return;
                menu.getComputer().markShellChanged();
                if (menu.getComputer() instanceof com.malice.terminalcraft.blockentity.TurtleBlockEntity) {
                    syncTurtleViewers(player, menu.getComputer());
                } else if (menu.getComputer() instanceof PocketShellComputer) {
                    syncShellTo(player, shell);
                } else if (menu.getComputer().getLevel() != null) {
                    menu.getComputer().getLevel().sendBlockUpdated(menu.getComputer().getBlockPos(),
                            menu.getComputer().getBlockState(), menu.getComputer().getBlockState(), 3);
                }
            });
            context.setPacketHandled(true);
        }
    }

    public static final class EditorResultPacket {
        private final int containerId;
        private final boolean success;
        private final boolean closed;
        private final String message;

        private EditorResultPacket(int containerId, boolean success, boolean closed, String message) {
            this.containerId = containerId;
            this.success = success;
            this.closed = closed;
            this.message = message;
        }

        public static void encode(EditorResultPacket packet, FriendlyByteBuf buffer) {
            buffer.writeVarInt(packet.containerId);
            buffer.writeBoolean(packet.success);
            buffer.writeBoolean(packet.closed);
            buffer.writeUtf(packet.message, 256);
        }

        public static EditorResultPacket decode(FriendlyByteBuf buffer) {
            return new EditorResultPacket(buffer.readVarInt(), buffer.readBoolean(),
                    buffer.readBoolean(), buffer.readUtf(256));
        }

        public static void handle(EditorResultPacket packet, Supplier<NetworkEvent.Context> contextSupplier) {
            NetworkEvent.Context context = contextSupplier.get();
            context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                    () -> () -> com.malice.terminalcraft.client.ClientShellPackets.applyEditorResult(
                            packet.containerId, packet.success, packet.closed, packet.message)));
            context.setPacketHandled(true);
        }
    }

    /**
     * Pushes authoritative shell state to the client open terminal screen.
     * Used for pocket terminals (no block entity sync path).
     */
    public static final class ShellSyncPacket {
        private final int containerId;
        private final CompoundTag shellTag;

        public ShellSyncPacket(int containerId, CompoundTag shellTag) {
            this.containerId = containerId;
            this.shellTag = shellTag == null ? new CompoundTag() : shellTag;
        }

        public static void encode(ShellSyncPacket pkt, FriendlyByteBuf buf) {
            buf.writeVarInt(pkt.containerId);
            buf.writeNbt(pkt.shellTag);
        }

        public static ShellSyncPacket decode(FriendlyByteBuf buf) {
            int containerId = buf.readVarInt();
            CompoundTag tag = buf.readNbt();
            return new ShellSyncPacket(containerId, tag == null ? new CompoundTag() : tag);
        }

        public static void handle(ShellSyncPacket pkt, Supplier<NetworkEvent.Context> ctxSupplier) {
            NetworkEvent.Context ctx = ctxSupplier.get();
            CompoundTag tag = pkt.shellTag;
            ctx.enqueueWork(() -> {
                if (!ShellSyncPolicy.isAdmissible(tag)) return;
                DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                        () -> () -> com.malice.terminalcraft.client.ClientShellPackets.applyShell(
                                pkt.containerId, tag));
            });
            ctx.setPacketHandled(true);
        }
    }
}
