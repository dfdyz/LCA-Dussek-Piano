package com.dfdyz.dpiano.common.block;

import com.dfdyz.dpiano.registries.ModInstruments;
import com.mojang.serialization.MapCodec;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.HorizontalDirectionalBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.ywzj.midi.all.AllInstruments;
import org.ywzj.midi.entity.InstrumentEntity;

public final class PianoBlock extends HorizontalDirectionalBlock {
    private static final MapCodec<PianoBlock> CODEC = simpleCodec(PianoBlock::new);
    private static final VoxelShape KEYS = box(0, 0, 3, 16, 9, 13);
    private static final VoxelShape NORTH = Shapes.or(KEYS, box(0, 9, 7, 16, 16, 13));
    private static final VoxelShape SOUTH = Shapes.or(KEYS, box(0, 9, 3, 16, 16, 9));
    private static final VoxelShape SIDE = box(3, 0, 0, 13, 9, 16);
    private static final VoxelShape EAST = Shapes.or(SIDE, box(3, 9, 0, 9, 16, 16));
    private static final VoxelShape WEST = Shapes.or(SIDE, box(7, 9, 0, 13, 16, 16));

    public PianoBlock(Properties properties) {
        super(properties);
        registerDefaultState(defaultBlockState().setValue(FACING, Direction.NORTH));
    }

    @Override protected MapCodec<PianoBlock> codec() { return CODEC; }

    @Override protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> builder) {
        builder.add(FACING);
    }

    @Override public BlockState getStateForPlacement(BlockPlaceContext context) {
        return defaultBlockState().setValue(FACING, context.getHorizontalDirection().getOpposite());
    }

    @Override protected VoxelShape getShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext context) {
        return switch (state.getValue(FACING)) {
            case SOUTH -> SOUTH;
            case EAST -> EAST;
            case WEST -> WEST;
            default -> NORTH;
        };
    }

    @Override protected InteractionResult useWithoutItem(BlockState state, Level level, BlockPos pos, Player player, BlockHitResult hit) {
        // Convert a pre-concert upright on first interaction, preserving its placement.
        if (!level.isClientSide && player.mayBuild()) {
            var instrument = AllInstruments.fromId(ModInstruments.GRAND_A);
            if (instrument == null) return InteractionResult.FAIL;
            var piano = new InstrumentEntity(level, ModInstruments.GRAND_A, instrument.getName());
            piano.setPos(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5);
            piano.setYRot(state.getValue(FACING).getOpposite().toYRot());
            if (level.addFreshEntity(piano) && !level.removeBlock(pos, false)) piano.discard();
        }
        return InteractionResult.sidedSuccess(level.isClientSide);
    }
}
