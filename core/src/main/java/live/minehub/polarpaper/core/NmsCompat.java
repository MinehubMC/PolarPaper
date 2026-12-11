package live.minehub.polarpaper.core;

import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

/**
 * NMS calls used by the shared code whose signatures differ between Minecraft versions, so they have to be compiled
 * against each version. Get the current one from {@link NmsCompats}
 */
public interface NmsCompat {

    BlockState parseBlockState(StringReader reader) throws CommandSyntaxException;

    CompoundTag saveBlockEntity(BlockEntity blockEntity, RegistryAccess registryAccess);

    void loadBlockEntity(BlockEntity blockEntity, CompoundTag data, RegistryAccess registryAccess, ProblemReporter problemReporter);

    @Nullable BlockEntity loadStaticBlockEntity(BlockPos pos, BlockState state, CompoundTag data, RegistryAccess registryAccess);

    ArgumentType<Identifier> identifierArgument();
}
