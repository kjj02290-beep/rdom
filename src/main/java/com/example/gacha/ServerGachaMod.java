package com.example.gacha;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.item.ItemArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.Container;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerInteractEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.*;

@Mod(ServerGachaMod.MOD_ID)
public class ServerGachaMod {
    public static final String MOD_ID = "servergacha";
    private static final int MAX_GACHAS = 20;
    private static final int ANIMATION_TICKS = 60;
    private static final Map<GlobalPos, Animation> ANIMATIONS = new LinkedHashMap<>();
    private static final Set<GlobalPos> BUSY_MACHINES = new HashSet<>();
    private static final Map<ItemEntity, Integer> DISPLAY_CLEANUP = new HashMap<>();

    public ServerGachaMod() {
        MinecraftForge.EVENT_BUS.register(this);
    }

    @Mod.EventBusSubscriber(modid = MOD_ID)
    public static class Events {
        @SubscribeEvent
        public static void onRegisterCommands(RegisterCommandsEvent event) {
            CommandDispatcher<CommandSourceStack> dispatcher = event.getDispatcher();
            for (int id = 1; id <= MAX_GACHAS; id++) {
                final int gachaId = id;
                dispatcher.register(Commands.literal("가챠" + id).requires(source -> source.hasPermission(2))
                    .then(Commands.literal("설치").executes(ctx -> installMachine(ctx.getSource(), gachaId)))
                    .then(Commands.literal("상자추가").executes(ctx -> addChest(ctx.getSource(), gachaId)))
                    .then(Commands.literal("상자제거").executes(ctx -> removeChest(ctx.getSource(), gachaId)))
                    .then(Commands.literal("상자목록").executes(ctx -> listChests(ctx.getSource(), gachaId)))
                    .then(Commands.literal("정보").executes(ctx -> showInfo(ctx.getSource(), gachaId)))
                    .then(Commands.literal("삭제").executes(ctx -> deleteGacha(ctx.getSource(), gachaId)))
                    .then(Commands.literal("보상")
                        .then(Commands.argument("item", ItemArgument.item(event.getBuildContext()))
                            .then(Commands.argument("count", IntegerArgumentType.integer(1, 64))
                                .executes(ctx -> setReward(ctx.getSource(), gachaId,
                                    ItemArgument.getItem(ctx, "item").getItem(),
                                    IntegerArgumentType.getInteger(ctx, "count"))))))
                    .then(Commands.literal("보상초기화").executes(ctx -> clearReward(ctx.getSource(), gachaId)))
                    .then(Commands.literal("가격")
                        .then(Commands.argument("item", ItemArgument.item(event.getBuildContext()))
                            .then(Commands.argument("count", IntegerArgumentType.integer(1, 64))
                                .executes(ctx -> setCost(ctx.getSource(), gachaId,
                                    ItemArgument.getItem(ctx, "item").getItem(),
                                    IntegerArgumentType.getInteger(ctx, "count"))))))
                    .then(Commands.literal("가격초기화").executes(ctx -> clearCost(ctx.getSource(), gachaId))));
            }
            dispatcher.register(Commands.literal("가챠목록").requires(source -> source.hasPermission(2)).executes(ctx -> listGachas(ctx.getSource())));
        }

        @SubscribeEvent
        public static void onRightClick(PlayerInteractEvent.RightClickBlock event) {
            if (event.getLevel().isClientSide || !(event.getEntity() instanceof ServerPlayer player)) return;
            ServerLevel level = (ServerLevel) event.getLevel();
            GlobalPos clicked = GlobalPos.of(level.dimension(), event.getPos());
            GachaSavedData data = GachaSavedData.get(player.getServer());
            int found = data.findMachine(clicked);
            if (found == 0) return;
            event.setCanceled(true);
            event.setCancellationResult(net.minecraft.world.InteractionResult.SUCCESS);
            LAST_CLICKED_MACHINE.put(player.getUUID(), clicked);
            startGacha(player, found);
        }

        @SubscribeEvent
        public static void onServerTick(TickEvent.ServerTickEvent event) {
            if (event.phase != TickEvent.Phase.END) return;

            Iterator<Map.Entry<ItemEntity, Integer>> cleanup = DISPLAY_CLEANUP.entrySet().iterator();
            while (cleanup.hasNext()) {
                Map.Entry<ItemEntity, Integer> entry = cleanup.next();
                int remaining = entry.getValue() - 1;
                if (remaining <= 0 || entry.getKey().isRemoved()) {
                    if (!entry.getKey().isRemoved()) entry.getKey().discard();
                    cleanup.remove();
                } else {
                    entry.setValue(remaining);
                }
            }

            if (ANIMATIONS.isEmpty()) return;
            Iterator<Map.Entry<GlobalPos, Animation>> iterator = ANIMATIONS.entrySet().iterator();
            while (iterator.hasNext()) {
                Animation animation = iterator.next().getValue();
                ServerPlayer player = animation.player;
                if (player.isRemoved() || !player.isAlive()) {
                    if (!animation.displayEntity.isRemoved()) animation.displayEntity.discard();
                    BUSY_MACHINES.remove(animation.machine);
                    iterator.remove();
                    continue;
                }
                animation.elapsed++;
                int interval = animation.elapsed < 18 ? 2 : animation.elapsed < 36 ? 4 : animation.elapsed < 52 ? 6 : 8;
                if (animation.elapsed % interval == 0 && !animation.displayItems.isEmpty()) {
                    ItemStack shown = animation.displayItems.get(animation.displayIndex++ % animation.displayItems.size());
                    animation.displayEntity.setItem(shown.copy());
                    player.displayClientMessage(Component.literal("§e" + shown.getHoverName().getString()), true);
                    float pitch = 0.65F + Math.min(animation.elapsed / (float) ANIMATION_TICKS, 1.0F) * 1.05F;
                    player.serverLevel().playSound(null, player.blockPosition(), SoundEvents.NOTE_BLOCK_PLING.value(),
                        SoundSource.PLAYERS, 0.55F, pitch);
                }
                if (animation.elapsed >= ANIMATION_TICKS) {
                    finishGacha(animation);
                    BUSY_MACHINES.remove(animation.machine);
                    iterator.remove();
                }
            }
        }
    }

    private static int installMachine(CommandSourceStack source, int id) throws CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        BlockPos pos = lookedAt(player);
        if (pos == null) return fail(source, "블록을 바라본 상태에서 사용해 주세요.");
        GlobalPos global = GlobalPos.of(player.serverLevel().dimension(), pos);
        GachaSavedData data = GachaSavedData.get(player.getServer());
        int alreadyAssigned = data.findMachine(global);
        if (alreadyAssigned != 0 && alreadyAssigned != id) return fail(source, "이미 " + alreadyAssigned + "번 가챠 기계로 등록된 블록입니다.");
        data.config(id).machines.add(global);
        data.setDirty();
        source.sendSuccess(() -> Component.literal(id + "번 가챠 기계를 등록했습니다: " + coords(pos)), false);
        return 1;
    }

    private static int addChest(CommandSourceStack source, int id) throws CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        BlockPos pos = lookedAt(player);
        if (pos == null) return fail(source, "상자를 바라본 상태에서 사용해 주세요.");
        pos = normalizeChestPos(player.serverLevel(), pos);
        Container container = getContainer(player.serverLevel(), pos);
        if (container == null) return fail(source, "바라보는 블록은 사용할 수 있는 상자가 아닙니다.");
        final BlockPos chestPos = pos;
        GlobalPos global = GlobalPos.of(player.serverLevel().dimension(), chestPos);
        GachaSavedData data = GachaSavedData.get(player.getServer());
        if (!data.config(id).chests.add(global)) return fail(source, "이미 연결된 상자입니다.");
        data.setDirty();
        source.sendSuccess(() -> Component.literal(id + "번 가챠에 상자를 연결했습니다: " + coords(chestPos)
            + " (" + container.getContainerSize() + "칸)"), false);
        return 1;
    }

    private static int removeChest(CommandSourceStack source, int id) throws CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        BlockPos pos = lookedAt(player);
        if (pos == null) return fail(source, "상자를 바라본 상태에서 사용해 주세요.");
        pos = normalizeChestPos(player.serverLevel(), pos);
        GlobalPos global = GlobalPos.of(player.serverLevel().dimension(), pos);
        GachaSavedData data = GachaSavedData.get(player.getServer());
        if (!data.config(id).chests.remove(global)) return fail(source, "해당 상자는 이 가챠에 연결되어 있지 않습니다.");
        data.setDirty();
        source.sendSuccess(() -> Component.literal(id + "번 가챠에서 상자 연결을 해제했습니다."), false);
        return 1;
    }

    private static int listChests(CommandSourceStack source, int id) {
        GachaConfig config = GachaSavedData.get(source.getServer()).config(id);
        source.sendSuccess(() -> Component.literal(id + "번 가챠 연결 상자: " + config.chests.size() + "개"), false);
        for (GlobalPos pos : config.chests) {
            source.sendSuccess(() -> Component.literal("- " + pos.dimension().location() + " " + coords(pos.pos())), false);
        }
        return 1;
    }

    private static int showInfo(CommandSourceStack source, int id) {
        GachaConfig config = GachaSavedData.get(source.getServer()).config(id);
        String reward = config.reward.isEmpty() ? "미설정" : config.reward.getHoverName().getString() + " x" + config.reward.getCount();
        String cost = config.cost.isEmpty() ? "미설정" : config.cost.getHoverName().getString() + " x" + config.cost.getCount();
        source.sendSuccess(() -> Component.literal(id + "번 가챠 정보 | 기계 " + config.machines.size()
            + "개 | 연출 상자 " + config.chests.size() + "개 | 가격 " + cost + " | 확정 보상 " + reward), false);
        return 1;
    }

    private static int deleteGacha(CommandSourceStack source, int id) {
        GachaSavedData data = GachaSavedData.get(source.getServer());
        data.remove(id);
        data.setDirty();
        source.sendSuccess(() -> Component.literal(id + "번 가챠 설정을 삭제했습니다. 실제 상자와 상자 속 아이템은 유지됩니다."), false);
        return 1;
    }

    private static int setReward(CommandSourceStack source, int id, Item item, int count) {
        GachaSavedData data = GachaSavedData.get(source.getServer());
        data.config(id).reward = new ItemStack(item, count);
        data.setDirty();
        ResourceLocation key = ForgeRegistries.ITEMS.getKey(item);
        source.sendSuccess(() -> Component.literal(id + "번 가챠 확정 보상을 " + key + " x" + count + "로 설정했습니다."), false);
        return 1;
    }

    private static int clearReward(CommandSourceStack source, int id) {
        GachaSavedData data = GachaSavedData.get(source.getServer());
        data.config(id).reward = ItemStack.EMPTY;
        data.setDirty();
        source.sendSuccess(() -> Component.literal(id + "번 가챠 확정 보상을 초기화했습니다."), false);
        return 1;
    }

    private static int setCost(CommandSourceStack source, int id, Item item, int count) {
        GachaSavedData data = GachaSavedData.get(source.getServer());
        data.config(id).cost = new ItemStack(item, count);
        data.setDirty();
        ResourceLocation key = ForgeRegistries.ITEMS.getKey(item);
        source.sendSuccess(() -> Component.literal(id + "번 가챠 가격을 " + key + " x" + count + "로 설정했습니다."), false);
        return 1;
    }

    private static int clearCost(CommandSourceStack source, int id) {
        GachaSavedData data = GachaSavedData.get(source.getServer());
        data.config(id).cost = ItemStack.EMPTY;
        data.setDirty();
        source.sendSuccess(() -> Component.literal(id + "번 가챠 가격을 초기화했습니다."), false);
        return 1;
    }

    private static int listGachas(CommandSourceStack source) {
        GachaSavedData data = GachaSavedData.get(source.getServer());
        int count = 0;
        for (int id = 1; id <= MAX_GACHAS; id++) {
            GachaConfig config = data.config(id);
            if (config.isEmpty()) continue;
            count++;
            final int current = id;
            String reward = config.reward.isEmpty() ? "보상 미설정" : config.reward.getHoverName().getString() + " x" + config.reward.getCount();
            String cost = config.cost.isEmpty() ? "가격 미설정" : config.cost.getHoverName().getString() + " x" + config.cost.getCount();
            source.sendSuccess(() -> Component.literal(current + "번 가챠 | 기계 " + config.machines.size()
                + "개 | 연출 상자 " + config.chests.size() + "개 | 가격 " + cost + " | 확정 보상 " + reward), false);
        }
        final int total = count;
        source.sendSuccess(() -> Component.literal("등록된 가챠: " + total + "개"), false);
        return 1;
    }

    private static void startGacha(ServerPlayer player, int id) {
        GachaSavedData data = GachaSavedData.get(player.getServer());
        GachaConfig config = data.config(id);
        GlobalPos machine = GlobalPos.of(player.serverLevel().dimension(), player.getOnPos());
        // The actual clicked machine is resolved from the player's current interaction position below.
        machine = findClickedMachine(player, id, config);
        if (machine == null) {
            player.displayClientMessage(Component.literal("가챠 기계 위치를 확인할 수 없습니다."), true);
            return;
        }
        if (BUSY_MACHINES.contains(machine)) {
            player.displayClientMessage(Component.literal("이 가챠 기계는 이미 작동 중입니다."), true);
            return;
        }
        if (config.reward.isEmpty()) {
            player.displayClientMessage(Component.literal("관리자가 /가챠" + id + " 보상 <아이템> <수량> 으로 보상을 설정해야 합니다."), true);
            return;
        }
        if (config.cost.isEmpty()) {
            player.displayClientMessage(Component.literal("관리자가 /가챠" + id + " 가격 <아이템> <수량> 으로 가격을 설정해야 합니다."), true);
            return;
        }
        if (!hasCostItems(player, config.cost)) {
            player.displayClientMessage(Component.literal("가격 부족: " + config.cost.getHoverName().getString()
                + " x" + config.cost.getCount() + " 필요"), true);
            return;
        }

        List<ItemStack> allSlots = new ArrayList<>();
        for (GlobalPos chestPos : config.chests) {
            ServerLevel chestLevel = player.getServer().getLevel(chestPos.dimension());
            if (chestLevel == null) continue;
            Container container = getContainer(chestLevel, chestPos.pos());
            if (container == null) continue;
            for (int slot = 0; slot < container.getContainerSize(); slot++) {
                ItemStack stack = container.getItem(slot).copy();
                allSlots.add(stack);
            }
        }
        // 연결 상자 아이템은 표시 연출용입니다. 보상은 관리자 설정값으로 고정됩니다.
        List<ItemStack> rouletteItems = new ArrayList<>();
        for (ItemStack slot : allSlots) {
            if (!slot.isEmpty()) rouletteItems.add(slot.copy());
        }
        if (allSlots.isEmpty()) {
            player.displayClientMessage(Component.literal("연결된 상자에서 슬롯을 읽을 수 없습니다. 상자를 다시 연결해 주세요."), true);
            return;
        }
        // 연출에 빈 칸은 표시하지 않고, 실제 아이템만 무작위 순서로 섞어 보여줍니다.
        if (rouletteItems.isEmpty()) {
            rouletteItems.add(new ItemStack(Items.PAPER));
        }
        shuffleDisplayItems(rouletteItems, player);
        ItemStack selected = config.reward.copy();
        boolean win = true;
        ItemStack firstDisplay = rouletteItems.get(0).copy();
        BlockPos machinePos = machine.pos();
        ItemEntity displayEntity = new ItemEntity(player.serverLevel(),
            machinePos.getX() + 0.5D, machinePos.getY() + 1.25D, machinePos.getZ() + 0.5D,
            firstDisplay);
        displayEntity.setNoGravity(true);
        displayEntity.setInvulnerable(true);
        displayEntity.setNeverPickUp();
        displayEntity.setUnlimitedLifetime();
        displayEntity.setDeltaMovement(0.0D, 0.0D, 0.0D);
        if (!player.serverLevel().addFreshEntity(displayEntity)) {
            player.displayClientMessage(Component.literal("가챠 표시 아이템을 생성하지 못했습니다."), true);
            return;
        }
        if (!consumeCostItems(player, config.cost)) {
            displayEntity.discard();
            player.displayClientMessage(Component.literal("가격 아이템을 차감하지 못했습니다. 다시 시도해 주세요."), true);
            return;
        }

        BUSY_MACHINES.add(machine);
        ANIMATIONS.put(machine, new Animation(player, machine, selected, rouletteItems, win, id, displayEntity));
        player.serverLevel().playSound(null, player.blockPosition(), SoundEvents.UI_BUTTON_CLICK.value(), SoundSource.PLAYERS, 0.7F, 1.0F);
    }

    private static void shuffleDisplayItems(List<ItemStack> items, ServerPlayer player) {
        for (int i = items.size() - 1; i > 0; i--) {
            int j = player.getRandom().nextInt(i + 1);
            Collections.swap(items, i, j);
        }
    }

    private static GlobalPos findClickedMachine(ServerPlayer player, int id, GachaConfig config) {
        // The interaction handler stores the exact clicked machine for this player.
        GlobalPos target = LAST_CLICKED_MACHINE.remove(player.getUUID());
        if (target != null && config.machines.contains(target)) return target;
        for (GlobalPos pos : config.machines) {
            if (pos.dimension().equals(player.serverLevel().dimension()) && pos.pos().distToCenterSqr(player.position()) < 9.0D) return pos;
        }
        return null;
    }

    private static final Map<UUID, GlobalPos> LAST_CLICKED_MACHINE = new HashMap<>();

    private static void finishGacha(Animation animation) {
        ServerPlayer player = animation.player;
        ServerLevel level = player.serverLevel();
        if (animation.win) {
            level.playSound(null, player.blockPosition(), SoundEvents.FIREWORK_ROCKET_LAUNCH, SoundSource.PLAYERS, 1.0F, 1.0F);
            level.playSound(null, player.blockPosition(), SoundEvents.FIREWORK_ROCKET_BLAST, SoundSource.PLAYERS, 1.0F, 1.0F);
            level.sendParticles(ParticleTypes.FIREWORK, player.getX(), player.getY() + 1.0D, player.getZ(), 24, 0.4D, 0.5D, 0.4D, 0.08D);
            player.sendSystemMessage(Component.literal("§a당첨! ").append(animation.result.getHoverName())
                .append(Component.literal(" x" + animation.result.getCount() + " 획득!")));
            giveItem(player, animation.result.copy());
            if (!animation.displayEntity.isRemoved()) {
                animation.displayEntity.setItem(animation.result.copy());
                DISPLAY_CLEANUP.put(animation.displayEntity, 40);
            }
        } else {
            level.playSound(null, player.blockPosition(), SoundEvents.GOAT_AMBIENT, SoundSource.PLAYERS, 1.0F, 1.0F);
            player.sendSystemMessage(Component.literal("§c꽝! 이번에는 보상이 없습니다."));
            if (!animation.displayEntity.isRemoved()) animation.displayEntity.discard();
        }
    }

    private static boolean hasCostItems(ServerPlayer player, ItemStack cost) {
        int total = 0;
        for (ItemStack stack : player.getInventory().items) {
            if (stack.is(cost.getItem())) total += stack.getCount();
        }
        for (ItemStack stack : player.getInventory().offhand) {
            if (stack.is(cost.getItem())) total += stack.getCount();
        }
        return total >= cost.getCount();
    }

    private static boolean consumeCostItems(ServerPlayer player, ItemStack cost) {
        if (!hasCostItems(player, cost)) return false;
        int remaining = cost.getCount();
        for (ItemStack stack : player.getInventory().items) {
            if (remaining <= 0) break;
            if (!stack.is(cost.getItem())) continue;
            int take = Math.min(remaining, stack.getCount());
            stack.shrink(take);
            remaining -= take;
        }
        for (ItemStack stack : player.getInventory().offhand) {
            if (remaining <= 0) break;
            if (!stack.is(cost.getItem())) continue;
            int take = Math.min(remaining, stack.getCount());
            stack.shrink(take);
            remaining -= take;
        }
        player.getInventory().setChanged();
        return remaining == 0;
    }

    private static void giveItem(ServerPlayer player, ItemStack stack) {
        if (stack.isEmpty()) return;
        ItemStack remainder = stack.copy();
        if (!player.getInventory().add(remainder) && !remainder.isEmpty()) {
            player.drop(remainder, false);
        }
    }

    private static BlockPos normalizeChestPos(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (!(state.getBlock() instanceof ChestBlock)) return pos;
        BlockPos canonical = pos;
        for (net.minecraft.core.Direction direction : net.minecraft.core.Direction.Plane.HORIZONTAL) {
            BlockPos neighborPos = pos.relative(direction);
            BlockState neighbor = level.getBlockState(neighborPos);
            if (neighbor.getBlock() == state.getBlock()
                && neighbor.hasProperty(ChestBlock.FACING)
                && state.hasProperty(ChestBlock.FACING)
                && neighbor.getValue(ChestBlock.FACING) == state.getValue(ChestBlock.FACING)) {
                if (neighborPos.compareTo(canonical) < 0) canonical = neighborPos;
            }
        }
        return canonical;
    }

    private static Container getContainer(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (state.getBlock() instanceof ChestBlock) {
            Container combined = ChestBlock.getContainer((ChestBlock) state.getBlock(), state, level, pos, true);
            if (combined != null) return combined;
        }
        BlockEntity blockEntity = level.getBlockEntity(pos);
        return blockEntity instanceof Container container ? container : null;
    }

    private static BlockPos lookedAt(ServerPlayer player) {
        HitResult hit = player.pick(6.0D, 0.0F, false);
        return hit instanceof BlockHitResult blockHit && hit.getType() == HitResult.Type.BLOCK ? blockHit.getBlockPos() : null;
    }

    private static int fail(CommandSourceStack source, String message) {
        source.sendFailure(Component.literal(message));
        return 0;
    }

    private static String coords(BlockPos pos) {
        return pos.getX() + ", " + pos.getY() + ", " + pos.getZ();
    }

    private static class Animation {
        final ServerPlayer player;
        final GlobalPos machine;
        final ItemStack result;
        final List<ItemStack> displayItems;
        final boolean win;
        final int gachaId;
        final ItemEntity displayEntity;
        int elapsed = 0;
        int displayIndex = 0;
        Animation(ServerPlayer player, GlobalPos machine, ItemStack result, List<ItemStack> displayItems, boolean win, int gachaId, ItemEntity displayEntity) {
            this.player = player; this.machine = machine; this.result = result;
            this.displayItems = displayItems; this.win = win; this.gachaId = gachaId;
            this.displayEntity = displayEntity;
        }
    }

    private static class GachaConfig {
        final Set<GlobalPos> machines = new LinkedHashSet<>();
        final Set<GlobalPos> chests = new LinkedHashSet<>();
        ItemStack reward = ItemStack.EMPTY;
        ItemStack cost = ItemStack.EMPTY;
        boolean isEmpty() { return machines.isEmpty() && chests.isEmpty() && reward.isEmpty() && cost.isEmpty(); }
    }

    public static class GachaSavedData extends net.minecraft.world.level.saveddata.SavedData {
        private final Map<Integer, GachaConfig> configs = new HashMap<>();
        static GachaSavedData get(MinecraftServer server) {
            return server.overworld().getDataStorage().computeIfAbsent(GachaSavedData::load, GachaSavedData::new, "server_gacha_data");
        }
        GachaConfig config(int id) { return configs.computeIfAbsent(id, ignored -> new GachaConfig()); }
        void remove(int id) { configs.remove(id); }
        int findMachine(GlobalPos pos) {
            for (int id = 1; id <= MAX_GACHAS; id++) if (config(id).machines.contains(pos)) return id;
            return 0;
        }
        static GachaSavedData load(CompoundTag tag) {
            GachaSavedData data = new GachaSavedData();
            ListTag entries = tag.getList("gachas", 10);
            for (int i = 0; i < entries.size(); i++) {
                CompoundTag entry = entries.getCompound(i);
                int id = entry.getInt("id");
                if (id < 1 || id > MAX_GACHAS) continue;
                GachaConfig config = data.config(id);
                config.reward = ItemStack.of(entry.getCompound("reward"));
                config.cost = ItemStack.of(entry.getCompound("cost"));
                readPositions(entry.getList("machines", 10), config.machines);
                readPositions(entry.getList("chests", 10), config.chests);
            }
            return data;
        }
        @Override public CompoundTag save(CompoundTag tag) {
            ListTag entries = new ListTag();
            for (Map.Entry<Integer, GachaConfig> pair : configs.entrySet()) {
                CompoundTag entry = new CompoundTag();
                entry.putInt("id", pair.getKey());
                entry.put("reward", pair.getValue().reward.save(new CompoundTag()));
                entry.put("cost", pair.getValue().cost.save(new CompoundTag()));
                entry.put("machines", writePositions(pair.getValue().machines));
                entry.put("chests", writePositions(pair.getValue().chests));
                entries.add(entry);
            }
            tag.put("gachas", entries);
            return tag;
        }
        private static ListTag writePositions(Set<GlobalPos> positions) {
            ListTag list = new ListTag();
            for (GlobalPos pos : positions) {
                CompoundTag tag = new CompoundTag();
                tag.putString("dimension", pos.dimension().location().toString());
                tag.putInt("x", pos.pos().getX()); tag.putInt("y", pos.pos().getY()); tag.putInt("z", pos.pos().getZ());
                list.add(tag);
            }
            return list;
        }
        private static void readPositions(ListTag list, Set<GlobalPos> output) {
            for (int i = 0; i < list.size(); i++) {
                CompoundTag tag = list.getCompound(i);
                ResourceLocation dimension = ResourceLocation.tryParse(tag.getString("dimension"));
                if (dimension == null) continue;
                output.add(GlobalPos.of(net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.DIMENSION, dimension),
                    new BlockPos(tag.getInt("x"), tag.getInt("y"), tag.getInt("z"))));
            }
        }
    }
}
