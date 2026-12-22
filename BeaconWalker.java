package com.example.beaconwalker;

import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.util.math.BlockPos;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.decoration.DisplayEntity;
import org.lwjgl.glfw.GLFW;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/** Правый Shift — меню настроек, Старт и Стоп. */
public class BeaconWalker implements ClientModInitializer {
    // === НАСТРОЙКИ ===
    private double RADIUS = 40;               // радиус обнаружения, блоки
    private Set<String> ALLOWED = Set.of("friend1", "friend2"); // ники в нижнем регистре
    private int[] SERVERS = {8, 9, 10, 11, 12, 13, 14, 15, 16, 17}; // номера в меню
    private int MODE = 1; // подраздел: 0 соло, 1 дуо, 2 трио, 3 клан
    private boolean modeChosen;
    private static final int TIMEOUT = 300;                // нет перехода 15 сек — повторяем
    private Object oldWorld; // мир, из которого уходим
    private int wait;        // сколько ждём перехода
    private static final int DELAY = 100;                  // пауза между командами, тики (100 = 5 сек)

    private int step;   // 0 = фарм, 1..4 = идёт переход
    private int timer;
    private int server;

    private boolean active;
    private boolean moving;
    private double targetX, targetZ;
    private BlockPos core; // найденное Ядро (якорь возрождения)
    private int scan;
    // поля меню: X, Z, якорь X Y Z, друзья, режим, номера, радиус
    private final String[] LABELS = {"X ядра", "Z ядра", "Друзья через пробел",
        "Режим 0-3", "Номера анархий", "Радиус",
        "монеты / опыт"};
    private final String[] values = {"", "", "", "1", "8 9 10 11 12 13 14 15 16 17", "40", ""};
    private String want = ""; // "монет", "опыт" или пусто = всё
    private final Path config = FabricLoader.getInstance().getConfigDir().resolve("suncore.txt");

    @Override
    public void onInitializeClient() {
        try {
            var lines = Files.readAllLines(config);
            for (int i = 0; i < Math.min(lines.size(), values.length); i++) values[i] = lines.get(i);
        } catch (IOException ignored) { } // ещё не сохраняли

        KeyBinding key = KeyBindingHelper.registerKeyBinding(new KeyBinding(
            "key.beaconwalker.menu", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_RIGHT_SHIFT, KeyBinding.Category.MISC));
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (key.wasPressed()) client.setScreen(new Menu());
        });

        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
    }

    private void tick(MinecraftClient client) {
        if (!active || client.player == null || client.world == null) return;

        // Переход: /hub -> компас -> Лайт -> номер -> /warp pvp. Дальше только после реальной смены мира
        if (step > 0) {
            if (--timer > 0) return;
            if (step == 3) {
                send(client, "warp pvp");
                step = 4;
                timer = DELAY;
            } else if (step == 4) {
                step = 0;
            } else if (client.world != oldWorld) {
                if (step == 1) joinAnarchy(client);
                else { step = 3; timer = DELAY; }
            } else if ((wait += 20) >= TIMEOUT) {
                if (client.currentScreen != null) client.player.closeHandledScreen();
                if (step == 1) { send(client, "hub"); wait = 0; }
                else joinAnarchy(client); // сервер полный и т.п. — пробуем другой
            } else {
                if (step == 2) useMenu(client);
                timer = 20;
            }
            return;
        }

        // Есть чужой в радиусе — уходим
        boolean stranger = client.world.getPlayers().stream().anyMatch(other ->
            other != client.player
            && client.player.distanceTo(other) <= RADIUS
            && !ALLOWED.contains(other.getGameProfile().name().toLowerCase(Locale.ROOT)));
        // чужой рядом или Ядро сейчас выдаёт не то — меняем анархию
        if (stranger || wrongPhase(client)) {
            release(client);
            oldWorld = client.world;
            wait = 0;
            send(client, "hub");
            step = 1;
            timer = DELAY;
            return;
        }

        if (--scan <= 0) { // раз в секунду: 48 блоков в стороны, 10 по высоте
            scan = 20;
            core = BlockPos.findClosest(client.player.getBlockPos(), 48, 10,
                pos -> client.world.getBlockState(pos).isOf(Blocks.RESPAWN_ANCHOR)).orElse(null);
        }
        // нашли Ядро — идём к нему, нет — к координатам из меню
        double tx = core != null ? core.getX() + 0.5 : targetX;
        double tz = core != null ? core.getZ() + 0.5 : targetZ;
        if (Double.isNaN(tx) || Double.isNaN(tz)) {
            release(client);
            return;
        }
        ItemEntity loot = null;
        for (var entity : client.world.getEntities()) {
            if (entity instanceof ItemEntity item
                    && item.squaredDistanceTo(tx, item.getY(), tz) <= 144
                    && Math.abs(item.getY() - client.player.getY()) < 2
                    && (loot == null || client.player.squaredDistanceTo(item) < client.player.squaredDistanceTo(loot))) {
                loot = item;
            }
        }
        double dx = (loot != null ? loot.getX() : tx) - client.player.getX();
        double dz = (loot != null ? loot.getZ() : tz) - client.player.getZ();

        // Ядро — твёрдый блок, поэтому у него останавливаемся чуть дальше
        if (dx * dx + dz * dz < (loot != null ? 0.3 : 2.5)) {
            if (moving) release(client);
            return;
        }

        float yaw = (float) Math.toDegrees(Math.atan2(dz, dx)) - 90f;
        client.player.setYaw(yaw);
        client.options.forwardKey.setPressed(true);
        // Прыгаем, если упёрлись в блок или плывём
        client.options.jumpKey.setPressed(
            client.player.horizontalCollision || client.player.isTouchingWater());
        moving = true;
    }

    // Читаем надпись над Ядром: «Сейчас выдаёт: Монеты»
    private boolean wrongPhase(MinecraftClient client) {
        if (want.isEmpty()) return false;
        for (var entity : client.world.getEntities()) {
            String text = "";
            if (entity instanceof DisplayEntity.TextDisplayEntity display && display.getData() != null) {
                text = display.getData().text().getString();
            } else if (entity.getCustomName() != null) {
                text = entity.getCustomName().getString();
            }
            text = text.toLowerCase(Locale.ROOT);
            int at = text.indexOf("выда");
            if (at >= 0) {
                String line = text.substring(at).split("\n")[0];
                return !line.contains(want);
            }
        }
        return false; // надпись не видна — продолжаем
    }

    private boolean apply() {
        try {
            targetX = values[0].isBlank() ? Double.NaN : Double.parseDouble(values[0].trim());
            targetZ = values[1].isBlank() ? Double.NaN : Double.parseDouble(values[1].trim());
            ALLOWED = Set.of(Arrays.stream(values[2].toLowerCase(Locale.ROOT).trim().split("\\s+"))
                .distinct().toArray(String[]::new));
            MODE = Math.max(0, Math.min(3, Integer.parseInt(values[3].trim())));
            SERVERS = Arrays.stream(values[4].trim().split("\\s+")).mapToInt(Integer::parseInt).toArray();
            RADIUS = Double.parseDouble(values[5].trim());
            String w = values[6].toLowerCase(Locale.ROOT).trim();
            want = w.startsWith("мон") ? "монет" : w.startsWith("оп") ? "опыт" : "";
            if (!w.isEmpty() && want.isEmpty()) return false;
            Files.write(config, Arrays.asList(values));
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private class Menu extends Screen {
        private String error = "";

        Menu() { super(Text.literal("BeaconWalker")); }

        @Override
        protected void init() {
            for (int i = 0; i < values.length; i++) {
                int n = i;
                var field = new TextFieldWidget(textRenderer, width / 2 - 30, 10 + i * 22, 180, 18,
                    Text.literal(LABELS[i]));
                field.setMaxLength(200);
                field.setText(values[i]);
                field.setChangedListener(text -> values[n] = text);
                addDrawableChild(field);
            }
            addDrawableChild(ButtonWidget.builder(Text.literal("Старт"), b -> {
                if (!apply()) { error = "Проверьте поля"; return; }
                active = true;
                step = 0;
                close();
            }).dimensions(width / 2 - 105, 180, 100, 20).build());
            addDrawableChild(ButtonWidget.builder(Text.literal("Стоп"), b -> {
                active = false;
                step = 0;
                release(client);
                close();
            }).dimensions(width / 2 + 5, 180, 100, 20).build());
        }

        @Override
        public void render(DrawContext context, int mouseX, int mouseY, float delta) {
            super.render(context, mouseX, mouseY, delta);
            for (int i = 0; i < LABELS.length; i++)
                context.drawTextWithShadow(textRenderer, LABELS[i], width / 2 - 150, 15 + i * 22, 0xFFFFFFFF);
            context.drawTextWithShadow(textRenderer, error, width / 2 - 40, 206, 0xFFFF5555);
        }
    }

    private void joinAnarchy(MinecraftClient client) {
        int next;
        do {
            next = SERVERS[ThreadLocalRandom.current().nextInt(SERVERS.length)];
        } while (SERVERS.length > 1 && next == server);
        server = next;
        oldWorld = client.world;
        wait = 0;
        step = 2;
        timer = DELAY;
        modeChosen = false;
    }

    // Один шаг в меню за вызов: компас -> «Лайт» -> номер анархии
    private void useMenu(MinecraftClient client) {
        if (client.currentScreen instanceof HandledScreen<?> screen) {
            String title = screen.getTitle().getString();
            var handler = screen.getScreenHandler();
            int size = handler.slots.size() - 36; // только слоты меню, без инвентаря
            boolean modes = title.contains("Выберите режим");
            boolean list = title.contains("Выбор Лайт анархии");
            // сначала подраздел: стойки в верхнем ряду, слоты 0..3
            if (list && (!modeChosen || size <= 18)) { // size 9 = номера ещё не открылись
                if (!handler.getSlot(MODE).getStack().isEmpty()) {
                    client.interactionManager.clickSlot(
                        handler.syncId, MODE, 0, SlotActionType.PICKUP, client.player);
                    modeChosen = true;
                }
                return;
            }
            // в списке первые два ряда — это категории, их пропускаем
            for (int i = list ? 18 : 0; i < size; i++) {
                ItemStack stack = handler.getSlot(i).getStack();
                if (stack.isEmpty()) continue;
                String name = Formatting.strip(stack.getName().getString());
                if ((modes && name.contains("Лайт")) || (list && stack.getCount() == server)) {
                    client.interactionManager.clickSlot(
                        handler.syncId, i, 0, SlotActionType.PICKUP, client.player);
                    return;
                }
            }
            return;
        }
        modeChosen = false; // меню закрыто — подраздел выбирать заново
        for (int i = 0; i < 9; i++) {
            if (client.player.getInventory().getStack(i).isOf(Items.COMPASS)) {
                client.player.getInventory().setSelectedSlot(i);
                client.interactionManager.interactItem(client.player, Hand.MAIN_HAND);
                return;
            }
        }
    }

    private void send(MinecraftClient client, String command) {
        client.player.networkHandler.sendChatCommand(command);
    }

    private void release(MinecraftClient client) {
        client.options.forwardKey.setPressed(false);
        client.options.jumpKey.setPressed(false);
        moving = false;
    }
}
