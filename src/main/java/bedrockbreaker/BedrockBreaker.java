package bedrockbreaker;

import bedrockbreaker.mixin.ClientLevelAccessor;
import com.mojang.datafixers.util.Pair;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.KeybindSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.settings.StringSetting;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.misc.Keybind;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.client.multiplayer.prediction.BlockStatePredictionHandler;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Vec3i;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;

public class BedrockBreaker extends Module {
    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<Keybind> breakBind = sgGeneral.add(new KeybindSetting.Builder()
        .name("break")
        .description("Attempts to break bedrock block in your crosshair.")
        .defaultValue(Keybind.none())
        .action(this::process)
        .build()
    );

    private final Setting<Keybind> nearbyBind = sgGeneral.add(new KeybindSetting.Builder()
        .name("break-nearby")
        .description("Attempts to break nearby bedrock blocks in range, one by one.")
        .defaultValue(Keybind.none())
        .action(this::processNearby)
        .build()
    );

    private final Setting<Boolean> allBlocks = sgGeneral.add(new BoolSetting.Builder()
        .name("all-blocks")
        .description("In this mode module will work for any block you target, not just Bedrock.")
        .defaultValue(false)
        .build()
    );

    private final Setting<Boolean> replace = sgGeneral.add(new BoolSetting.Builder()
        .name("replace")
        .description("Replace bedrock with another block (to prevent items falling into the void).")
        .defaultValue(false)
        .build()
    );

    private final Setting<String> replaceBlockId = sgGeneral.add(new StringSetting.Builder()
        .name("replace-block-id")
        .description("Replace block ID.")
        .defaultValue(Blocks.NETHERRACK.builtInRegistryHolder().key().identifier().toString())
        .visible(replace::get)
        .build()
    );

    @SuppressWarnings("unused")
    private final Direction[] horizontal = new Direction[] { Direction.EAST, Direction.WEST, Direction.NORTH, Direction.SOUTH };
    private final Queue<BlockPos> queue = new ArrayDeque<>();
    private BlockPos bedrockPos;
    private Direction pistonDirection;
    private BlockPos pistonPos;
    private float blockDestroyProgress;
    private int blockDestroySeqNumber;
    private BlockPos leverPos;
    private BlockHitResult leverPlaceHitResult;
    private State state = State.INIT;
    private int tickCount;

    public BedrockBreaker() {
        super(BedrockBreakerAddon.CATEGORY, "bedrock-breaker", "Breaks bedrock with single button click.");
    }

    @Override
    public void onDeactivate() {
        queue.clear();
        reset(null);
    }

    @Override
    public String getInfoString() {
        return getStatus();
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        onClientTickEnd();
    }

    public void process() {
        if (mc.player == null) {
            return;
        }
        if (mc.level == null) {
            return;
        }
        if (mc.hitResult == null) {
            return;
        }
        if (mc.hitResult.getType() != HitResult.Type.BLOCK) {
            return;
        }

        BlockHitResult hitResult = (BlockHitResult) mc.hitResult;
        BlockPos pos = hitResult.getBlockPos();
        if (!isValidBlock(pos)) {
            return;
        }

        if (bedrockPos != null && bedrockPos.equals(pos)) {
            return;
        }

        if (state == State.INIT) {
            start(pos);
        } else {
            queue.add(pos.immutable());
        }
    }

    public void processNearby() {
        if (mc.player == null) {
            return;
        }
        if (mc.level == null) {
            return;
        }

        //Predicate<BlockPos> condition = pos -> Math.abs(pos.getX()) <= 100 && Math.abs(pos.getZ()) <= 100;
        Predicate<BlockPos> condition = pos -> true;

        Vec3 eyePos = mc.player.getEyePosition(1);
        List<BlockPos> positions = getNearbyPositions(eyePos, 4);
        Map<Integer, List<BlockPos>> map = positions.stream().collect(Collectors.groupingBy(Vec3i::getY));
        for (int y : map.keySet().stream().sorted(Comparator.reverseOrder()).toList()) {
            List<BlockPos> layer = map.get(y);
            if (layer.stream().anyMatch(p -> condition.test(p) && isValidBlock(p))) {
                for (BlockPos pos : layer) {
                    if (condition.test(pos) && isValidBlock(pos)) {
                        queue.add(pos);
                    }
                }
                break;
            }
        }
    }

    public String getStatus() {
        return switch (state) {
            case BREAK_PISTON_PROGRESS, BREAK_REMAINING_PISTON_PROGRESS -> state + " " + Math.round(blockDestroyProgress * 100) + "%";
            default -> state.toString();
        };
    }

    private void onClientTickEnd() {
        if (mc.player == null) {
            return;
        }
        if (mc.level == null) {
            return;
        }

        if (state == State.INIT) {
            if (!queue.isEmpty()) {
                start(queue.remove());
            }
        }

        if (bedrockPos == null) {
            return;
        }

        tickCount++;
        state.handle(this);
    }

    private void handleStart() {
        int pistonSlot = findItem(Items.PISTON);
        if (pistonSlot < 0) {
            reset("Cannot find piston on hotbar");
            return;
        }

        // check if we have 2 free blocks in some direction: one block for piston and second block for extended piston
        pistonDirection = null;
        for (Direction direction : sortByDistance(bedrockPos, new Direction[] { Direction.UP, Direction.DOWN })) {
            BlockPos piston1 = bedrockPos.relative(direction);
            if (!mc.level.getBlockState(piston1).canBeReplaced()) {
                continue;
            }
            BlockPos piston2 = piston1.relative(direction);
            if (!mc.level.getBlockState(piston2).canBeReplaced()) {
                continue;
            }
            if (!isValidY(piston2.getY())) {
                continue;
            }
            pistonDirection = direction;
            break;
        }

        if (pistonDirection == null) {
            reset("Cannot find location to place piston");
            return;
        }

        pistonPos = bedrockPos.relative(pistonDirection);

        if (!findLocationForLever()) {
            reset("Cannot find location to place lever");
            return;
        }

        if (!createPacketPlan(pistonPos, facing(pistonDirection))) {
            reset("Cannot place initial piston");
            return;
        }

        mc.player.connection.send(new ServerboundSetCarriedItemPacket(pistonSlot));
        if (!createPacketPlan(pistonPos, facing(pistonDirection))) {
            reset("Unexpected piston placing plan apply result");
            return;
        }

        state = State.PLACE_LEVER;
        state.handle(this);
    }

    private void handlePlaceLever() {
        int leverSlot = findItem(Items.LEVER);
        if (leverSlot < 0) {
            reset("Cannot find lever on hotbar");
            return;
        }

        mc.player.connection.send(new ServerboundSetCarriedItemPacket(leverSlot));
        mc.player.connection.send(new ServerboundUseItemOnPacket(
                InteractionHand.MAIN_HAND,
                leverPlaceHitResult,
                getSequenceNumber()));

        state = State.BREAK_PISTON_START;
        state.handle(this);
    }

    private void handleBreakPistonStart() {
        tickCount = 0;

        // equip pickaxe if present
        int pickaxeSlot = findPickaxe();
        if (pickaxeSlot >= 0) {
            mc.player.getInventory().setSelectedSlot(pickaxeSlot);
        }
        mc.player.connection.send(new ServerboundSetCarriedItemPacket(mc.player.getInventory().getSelectedSlot()));

        blockDestroyProgress = getPistonDestroyProgress();
        blockDestroySeqNumber = getSequenceNumber();

        mc.player.connection.send(new ServerboundPlayerActionPacket(
                ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK,
                pistonPos,
                Direction.UP,
                blockDestroySeqNumber));

        state = State.BREAK_PISTON_PROGRESS;
        tickCount = 0;
    }

    private void handleBreakPistonProgress() {
        blockDestroyProgress += getPistonDestroyProgress();
        if (blockDestroyProgress >= 1) {
            // activate lever
            mc.player.connection.send(new ServerboundUseItemOnPacket(
                    InteractionHand.MAIN_HAND,
                    new BlockHitResult(leverPos.getCenter(), Direction.UP, leverPos, false),
                    getSequenceNumber()));

            state = State.WAIT_PISTON_EXTEND;
            tickCount = 0;
        } else {
            if (tickCount > 50) {
                reset("Wait piston break timeout");
            }
        }
    }

    private void handleWaitPistonExtend() {
        if (mc.level.getBlockState(pistonPos.relative(pistonDirection)).getBlock() == Blocks.PISTON_HEAD) {
            // deactivate lever
            mc.player.connection.send(new ServerboundUseItemOnPacket(
                    InteractionHand.MAIN_HAND,
                    new BlockHitResult(leverPos.getCenter(), Direction.UP, leverPos, false),
                    getSequenceNumber()));

            // break piston
            mc.player.connection.send(new ServerboundPlayerActionPacket(
                    ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK,
                    pistonPos,
                    Direction.UP,
                    blockDestroySeqNumber));

            mc.level.destroyBlock(pistonPos, false);
            mc.level.destroyBlock(pistonPos.relative(pistonDirection), false);

            state = State.PLACE_REVERSE_PISTON;
            state.handle(this);
        } else {
            if (tickCount > 10) {
                reset("Wait for piston extend timeout");
            }
        }
    }

    private void handlePlaceReversePiston() {
        int pistonSlot = findItem(Items.PISTON);
        if (pistonSlot < 0) {
            reset("Cannot select piston");
            return;
        }

        if (!createPacketPlan(pistonPos, facing(pistonDirection.getOpposite()))) {
            reset("Cannot place reverse piston");
            return;
        }

        mc.player.connection.send(new ServerboundSetCarriedItemPacket(pistonSlot));
        if (!createPacketPlan(pistonPos, facing(pistonDirection.getOpposite()))) {
            reset("Unexpected piston placing plan apply result");
            return;
        }

        state = State.WAIT_BEDROCK_BREAK;
        tickCount = 0;
    }

    private void handleWaitBedrockBreak() {
        if (mc.level.getBlockState(bedrockPos).isAir() && !mc.level.getBlockState(pistonPos.relative(pistonDirection)).is(Blocks.MOVING_PISTON)) {
            if (replace.get()) {
                Item item = BuiltInRegistries.ITEM.get(Identifier.parse(replaceBlockId.get())).map(holder -> holder.value()).orElse(null);
                if (item == null) {
                    reset(replaceBlockId.get() + " is not valid block ID");
                    return;
                }

                int replaceBlockSlot = findItem(item);
                if (replaceBlockSlot < 0) {
                    reset("Cannot select replacement block");
                    return;
                }

                if (!createPacketPlan(bedrockPos, PlaceMethod.FROM_HORIZONTAL)) {
                    reset("Cannot place replacement block");
                    return;
                }

                mc.player.connection.send(new ServerboundSetCarriedItemPacket(replaceBlockSlot));
                if (!createPacketPlan(bedrockPos, PlaceMethod.FROM_HORIZONTAL)) {
                    reset("Unexpected replace block placing plan apply result");
                    return;
                }
            }

            if (mc.level.getBlockState(leverPos).is(Blocks.LEVER)) {
                state = State.BREAK_REMAINING_LEVER_START;
            } else {
                state = State.BREAK_REMAINING_PISTON_START;
            }
            state.handle(this);
            tickCount = 0;
        } else {
            if (tickCount > 20) {
                reset("Wait for bedrock break timeout");
            }
        }
    }

    private void handleBreakRemainingLeverStart() {
        blockDestroyProgress = getLeverDestroyProgress();
        blockDestroySeqNumber = getSequenceNumber();

        mc.player.connection.send(new ServerboundPlayerActionPacket(
                ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK,
                leverPos,
                Direction.DOWN,
                blockDestroySeqNumber));

        state = State.BREAK_REMAINING_LEVER_PROGRESS;
    }

    private void handleBreakRemainingLeverProgress() {
        blockDestroyProgress += getLeverDestroyProgress();
        if (blockDestroyProgress >= 1) {
            mc.player.connection.send(new ServerboundPlayerActionPacket(
                    ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK,
                    leverPos,
                    Direction.DOWN,
                    blockDestroySeqNumber));

            state = State.BREAK_REMAINING_PISTON_START;
            state.handle(this);
        } else {
            if (tickCount > 30) {
                reset("Lever break timeout");
            }
        }
    }

    private void handleBreakRemainingPistonStart() {
        int pickaxeSlot = findPickaxe();
        if (pickaxeSlot >= 0) {
            mc.player.getInventory().setSelectedSlot(pickaxeSlot);
        }

        mc.player.connection.send(new ServerboundSetCarriedItemPacket(mc.player.getInventory().getSelectedSlot()));

        blockDestroyProgress = getPistonDestroyProgress();
        blockDestroySeqNumber = getSequenceNumber();

        mc.player.connection.send(new ServerboundPlayerActionPacket(
                ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK,
                pistonPos,
                Direction.DOWN,
                blockDestroySeqNumber));

        state = State.BREAK_REMAINING_PISTON_PROGRESS;
        tickCount = 0;
    }

    private void handleBreakRemainingPistonProgress() {
        blockDestroyProgress += getPistonDestroyProgress();
        if (blockDestroyProgress >= 1) {
            mc.player.connection.send(new ServerboundPlayerActionPacket(
                    ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK,
                    pistonPos,
                    Direction.DOWN,
                    blockDestroySeqNumber));

            mc.level.destroyBlock(pistonPos, false);

            reset(null);

            if (!queue.isEmpty()) {
                start(queue.remove());
            }
        } else {
            if (tickCount > 50) {
                reset("Wait for remaining piston break timeout");
            }
        }
    }

    private boolean findLocationForLever() {
        leverPos = null;

        // find location for lever around bedrock
        for (Direction direction : sortByDistance(bedrockPos, Direction.values())) {
            BlockPos possibleLeverPos = bedrockPos.relative(direction);
            if (direction == pistonDirection) {
                continue;
            }
            if (!mc.level.getBlockState(possibleLeverPos).canBeReplaced()) {
                continue;
            }
            if (!isValidY(possibleLeverPos.getY())) {
                continue;
            }

            BlockHitResult hit = new BlockHitResult(
                    bedrockPos.getCenter().add(direction.getUnitVec3().multiply(0.5, 0.5, 0.5)),
                    direction,
                    bedrockPos,
                    false);
            BlockState leverBlockState = Blocks.LEVER.getStateForPlacement(new BlockPlaceContext(
                    mc.player,
                    InteractionHand.MAIN_HAND,
                    new ItemStack(Items.LEVER, 1),
                    hit));
            if (leverBlockState == null) {
                continue;
            }
            if (isLeverStateMatch(leverBlockState, direction)) {
                leverPos = possibleLeverPos;
                leverPlaceHitResult = hit;
                return true;
            }
        }

        // find location for lever around piston
        for (Direction direction : sortByDistance(pistonPos, Direction.values())) {
            if (direction == pistonDirection) {
                continue;
            }
            if (direction == pistonDirection.getOpposite()) {
                continue;
            }
            BlockPos possibleLeverPos = pistonPos.relative(direction);
            if (!mc.level.getBlockState(possibleLeverPos).canBeReplaced()) {
                continue;
            }
            if (!isValidY(possibleLeverPos.getY())) {
                continue;
            }
            for (Direction dir : sortByDistance(possibleLeverPos, Direction.values())) {
                BlockPos possibleSupportPos = possibleLeverPos.relative(dir);
                if (possibleSupportPos.equals(pistonPos)) {
                    continue; // do not attach lever to piston
                }
                if (mc.level.getBlockState(possibleSupportPos).canBeReplaced()) {
                    continue;
                }
                BlockHitResult hit = new BlockHitResult(
                        possibleSupportPos.getCenter().add(dir.getOpposite().getUnitVec3().multiply(0.5, 0.5, 0.5)),
                        dir.getOpposite(),
                        possibleSupportPos,
                        false);
                BlockState leverBlockState = Blocks.LEVER.getStateForPlacement(new BlockPlaceContext(
                        mc.player,
                        InteractionHand.MAIN_HAND,
                        new ItemStack(Items.LEVER, 1),
                        hit));
                if (leverBlockState == null) {
                    continue;
                }
                if (isLeverStateMatch(leverBlockState, dir.getOpposite())) {
                    leverPos = possibleLeverPos;
                    leverPlaceHitResult = hit;
                    return true;
                }
            }
        }

        return false;
    }

    private boolean createPacketPlan(BlockPos pos, PlaceMethod method) {
        if (mc.level == null || mc.player == null) {
            return false;
        }

        BlockState currentState = mc.level.getBlockState(pos);
        if (!currentState.canBeReplaced()) {
            return false;
        }

        CollisionContext collisioncontext = CollisionContext.of(mc.player);
        if (!mc.level.isUnobstructed(Blocks.STONE.defaultBlockState(), pos, collisioncontext)) {
            return false;
        }

        for (Direction direction : method.allowed) {
            BlockPos neighbourPos = pos.relative(direction);
            BlockState neighbourState = mc.level.getBlockState(neighbourPos);
            if (!neighbourState.canBeReplaced()) {
                Rotation rotation = method.rotation;
                if (rotation == null) {
                    mc.player.connection.send(new ServerboundUseItemOnPacket(
                            InteractionHand.MAIN_HAND,
                            new BlockHitResult(pos.getCenter(), direction.getOpposite(), neighbourPos, false),
                            getSequenceNumber()));
                    return true;
                } else {
                    if (method.delayedRotation) {
                        return false; // not possible
                    }
                    Rotation playerRot = new Rotation(mc.player.getXRot(), mc.player.getYRot());
                    Rotation closest = Rotation.findClosest(playerRot, rotation, method.look);
                    mc.player.connection.send(new ServerboundMovePlayerPacket.Rot(
                            closest.yRot(),
                            closest.xRot(),
                            mc.player.onGround(),
                            false));
                    mc.player.connection.send(new ServerboundUseItemOnPacket(
                            InteractionHand.MAIN_HAND,
                            new BlockHitResult(pos.getCenter(), direction.getOpposite(), neighbourPos, false),
                            getSequenceNumber()));
                    return true;
                }
            }
        }

        return false;
    }

    private float getPistonDestroyProgress() {
        return Blocks.PISTON.defaultBlockState().getDestroyProgress(mc.player, mc.level, pistonPos);
    }

    private float getLeverDestroyProgress() {
        return Blocks.LEVER.defaultBlockState().getDestroyProgress(mc.player, mc.level, pistonPos);
    }

    private boolean isValidBlock(BlockPos pos) {
        return allBlocks.get() || mc.level.getBlockState(pos).is(Blocks.BEDROCK);
    }

    private int findItem(Item item) {
        Inventory inventory = mc.player.getInventory();
        for (int i = 0; i < 9; i++) {
            if (inventory.getItem(i).is(item)) {
                return i;
            }
        }

        return -1;
    }

    private int findPickaxe() {
        Inventory inventory = mc.player.getInventory();
        for (int i = 0; i < 9; i++) {
            if (inventory.getItem(i).tags().anyMatch(tag -> tag == ItemTags.PICKAXES)) {
                return i;
            }
        }

        return -1;
    }

    private int getSequenceNumber() {
        BlockStatePredictionHandler handler = ((ClientLevelAccessor) mc.level).getPredictionHandler();
        handler.startPredicting();
        int num = handler.currentSequence();
        handler.close();
        return num;
    }

    private boolean isValidY(int y) {
        DimensionType dimension = mc.level.dimensionType();
        return dimension.minY() <= y && y < dimension.minY() + dimension.height();
    }

    private Direction[] sortByDistance(BlockPos origin, Direction[] directions) {
        return Arrays.stream(directions)
                .map(d -> new Pair<>(d, origin.relative(d).distToCenterSqr(mc.player.getEyePosition())))
                .sorted(Comparator.comparingDouble(Pair::getSecond))
                .map(Pair::getFirst)
                .toArray(Direction[]::new);
    }

    private boolean isLeverStateMatch(BlockState blockState, Direction direction) {
        return switch (direction) {
            case UP -> blockState.getValue(LeverBlock.FACE) == AttachFace.FLOOR;
            case DOWN -> blockState.getValue(LeverBlock.FACE) == AttachFace.CEILING;
            default -> blockState.getValue(LeverBlock.FACE) == AttachFace.WALL && blockState.getValue(LeverBlock.FACING) == direction;
        };
    }

    private void start(BlockPos pos) {
        if (mc.level == null) {
            return;
        }

        if (!isValidBlock(pos)) {
            return;
        }

        bedrockPos = pos;
        state = State.START;
        tickCount = 0;
    }

    private void reset(String message) {
        bedrockPos = null;
        state = State.INIT;
        tickCount = 0;

        if (mc.player != null && mc.player.connection != null) {
            mc.player.connection.send(new ServerboundSetCarriedItemPacket(mc.player.getInventory().getSelectedSlot()));
        }

        if (message != null) {
            error(message);
        }
    }

    private List<BlockPos> getNearbyPositions(Vec3 source, double maxRange) {
        double maxRangeSqr = maxRange * maxRange;
        int delta = (int) Math.ceil(maxRange) + 1;

        int xc = (int) Math.round(source.x);
        int yc = (int) Math.round(source.y);
        int zc = (int) Math.round(source.z);
        int x1 = xc - delta;
        int x2 = xc + delta;
        int y1 = Math.max(yc - delta, mc.level.getMinY());
        int y2 = Math.min(yc + delta, mc.level.getMaxY());
        int z1 = zc - delta;
        int z2 = zc + delta;

        List<BlockPos> positions = new ArrayList<>();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int x = x1; x <= x2; x++) {
            pos.setX(x);
            for (int y = y1; y <= y2; y++) {
                pos.setY(y);
                for (int z = z1; z <= z2; z++) {
                    pos.setZ(z);

                    double distanceSqr = pos.distToCenterSqr(source);
                    if (distanceSqr > maxRangeSqr) {
                        continue;
                    }

                    positions.add(pos.immutable());
                }
            }
        }

        positions.sort(Comparator.comparingDouble(p -> p.distToCenterSqr(source)));
        return positions;
    }

    private static PlaceMethod facing(Direction direction) {
        return switch (direction) {
            case UP -> PlaceMethod.FACING_TOP;
            case DOWN -> PlaceMethod.FACING_BOTTOM;
            case EAST -> PlaceMethod.FACING_EAST;
            case WEST -> PlaceMethod.FACING_WEST;
            case NORTH -> PlaceMethod.FACING_NORTH;
            case SOUTH -> PlaceMethod.FACING_SOUTH;
        };
    }

    private enum PlaceMethod {
        FACING_TOP(new Rotation(90, Float.NaN), Direction.DOWN, false, Direction.values()),
        FACING_BOTTOM(new Rotation(-90, Float.NaN), Direction.UP, false, Direction.values()),
        FACING_EAST(new Rotation(0, 90), Direction.WEST, true, Direction.values()),
        FACING_WEST(new Rotation(0, -90), Direction.EAST, true, Direction.values()),
        FACING_SOUTH(new Rotation(0, -180), Direction.NORTH, true, Direction.values()),
        FACING_NORTH(new Rotation(0, 0), Direction.SOUTH, true, Direction.values()),
        FROM_HORIZONTAL(null, null, false, new Direction[] { Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST });

        private final Rotation rotation;
        private final Direction look;
        private final boolean delayedRotation;
        private final Direction[] allowed;

        PlaceMethod(Rotation rotation, Direction look, boolean delayedRotation, Direction[] allowed) {
            this.rotation = rotation;
            this.look = look;
            this.delayedRotation = delayedRotation;
            this.allowed = allowed;
        }
    }

    private record Rotation(float xRot, float yRot) {
        private static Rotation findClosest(Rotation current, Rotation target, Direction direction) {
            if (target == null) {
                return null;
            }

            final float step = 2.5f;
            float xRot = current.xRot();
            float yRot = current.yRot();
            while (nearestDirection(xRot, yRot) != direction) {
                float deltaXRot = target.xRot - xRot;
                float deltaYRot = deltaYRot(target.yRot, yRot);
                double len = Math.sqrt(deltaXRot * deltaXRot + deltaYRot * deltaYRot);
                double xRotFactor = Math.abs(deltaXRot) / len;
                double yRotFactor = Math.abs(deltaYRot) / len;
                xRot += (float) (Math.signum(deltaXRot) * step * xRotFactor);
                yRot += (float) (Math.signum(deltaYRot) * step * yRotFactor);
            }

            return new Rotation(xRot, yRot);
        }

        private static float deltaYRot(float yRot1, float yRot2) {
            if (Float.isNaN(yRot1) || Float.isNaN(yRot2)) {
                return 0;
            } else {
                float delta = yRot1 - yRot2;
                while (delta < -180) {
                    delta += 360;
                }
                while (delta >= 180) {
                    delta -= 360;
                }
                return delta;
            }
        }

        private static Direction nearestDirection(float xRotDegrees, float yRotDegrees) {
            float xRad = xRotDegrees * ((float) Math.PI / 180F);
            float yRad = -yRotDegrees * ((float) Math.PI / 180F);

            float sinX = Mth.sin(xRad);
            float cosX = Mth.cos(xRad);
            float sinY = Mth.sin(yRad);
            float cosY = Mth.cos(yRad);

            boolean east = sinY > 0F;
            boolean up = sinX < 0F;
            boolean south = cosY > 0F;

            float magEW = east ? sinY : -sinY;
            float magUD = up ? -sinX : sinX;
            float magNS = south ? cosY : -cosY;

            float projEW = magEW * cosX;
            float projNS = magNS * cosX;

            Direction dirEW = east ? Direction.EAST : Direction.WEST;
            Direction dirUD = up ? Direction.UP : Direction.DOWN;
            Direction dirNS = south ? Direction.SOUTH : Direction.NORTH;

            if (magEW > magNS) {
                return (magUD > projEW) ? dirUD : dirEW;
            } else {
                return (magUD > projNS) ? dirUD : dirNS;
            }
        }
    }

    private enum State {
        INIT(instance -> {}),
        START(BedrockBreaker::handleStart),
        PLACE_LEVER(BedrockBreaker::handlePlaceLever),
        BREAK_PISTON_START(BedrockBreaker::handleBreakPistonStart),
        BREAK_PISTON_PROGRESS(BedrockBreaker::handleBreakPistonProgress),
        WAIT_PISTON_EXTEND(BedrockBreaker::handleWaitPistonExtend),
        PLACE_REVERSE_PISTON(BedrockBreaker::handlePlaceReversePiston),
        WAIT_BEDROCK_BREAK(BedrockBreaker::handleWaitBedrockBreak),
        BREAK_REMAINING_LEVER_START(BedrockBreaker::handleBreakRemainingLeverStart),
        BREAK_REMAINING_LEVER_PROGRESS(BedrockBreaker::handleBreakRemainingLeverProgress),
        BREAK_REMAINING_PISTON_START(BedrockBreaker::handleBreakRemainingPistonStart),
        BREAK_REMAINING_PISTON_PROGRESS(BedrockBreaker::handleBreakRemainingPistonProgress);

        private final Consumer<BedrockBreaker> action;

        State(Consumer<BedrockBreaker> action) {
            this.action = action;
        }

        public void handle(BedrockBreaker instance) {
            action.accept(instance);
        }
    }
}
