package blockagent;

import net.minecraft.SharedConstants;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponentInitializers;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.RegistryDataLoader;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.RegistryLayer;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.tags.TagLoader;

import java.util.List;

/**
 * 不進遊戲的測試要用原版資料時先呼叫 {@link #boot}：註冊表之外，連原版資料包的標籤與物品元件也綁上。
 * 只做 {@code Bootstrap.bootStrap()} 時兩者都沒有綁定：{@code state.is(BlockTags.X)} 丟出「Tags not bound」，
 * {@code new ItemStack(Items.X)} 丟出「Components not bound yet」。
 *
 * <p>內容讀的是遊戲 jar 裡的原版資料包，照伺服器載入世界的順序走同一段原版程式(javap 26.3 {@code WorldLoader.load}、
 * {@code ReloadableServerResources.loadResources})：內建註冊表的標籤({@link TagLoader#loadTagsForExistingRegistries})、
 * 資料驅動的註冊表({@link RegistryDataLoader#load}，物品元件會引用傷害類型等標籤)、物品元件
 * ({@code BuiltInRegistries.DATA_COMPONENT_INITIALIZERS})。標籤只接受凍結過的註冊表({@code MappedRegistry.prepareTagReload})；
 * Fabric 把凍結延到遊戲啟動的後段，這裡照原版 {@code BuiltInRegistries.freeze} 的做法自己先凍結(標籤先綁成空的再凍結)。
 */
public final class Vanilla {
	private static boolean booted;
	/** 伺服器載入世界後的註冊表(內建加上資料驅動的，例如附魔)。 */
	private static RegistryAccess registries;

	private Vanilla() {
	}

	public static synchronized void boot() {
		if (booted) return;
		SharedConstants.tryDetectVersion();
		Bootstrap.bootStrap();
		for (Registry<?> registry : BuiltInRegistries.REGISTRY) {
			((MappedRegistry<?>) registry).bindAllTagsToEmpty();
			registry.freeze();
		}
		PackResources pack = ServerPacksSource.createVanillaPackSource().fullResources();
		try (var data = new MultiPackResourceManager(PackType.SERVER_DATA, List.of(pack))) {
			var layers = RegistryLayer.createRegistryAccess();
			var tags = TagLoader.loadTagsForExistingRegistries(data, layers.getLayer(RegistryLayer.STATIC));
			RegistryAccess.Frozen world = RegistryDataLoader.load(data, TagLoader.buildUpdatedLookups(layers.getAccessForLoading(RegistryLayer.WORLD), tags),
				RegistryDataLoader.WORLD_REGISTRIES, Runnable::run).join();
			tags.forEach(Registry.PendingTags::apply);
			registries = layers.replaceFrom(RegistryLayer.WORLD, world).compositeAccess();
			BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(registries).forEach(DataComponentInitializers.PendingComponents::apply);
		}
		booted = true;
	}

	/** {@link #boot} 載入的註冊表，給假世界的 {@code Level.registryAccess()} 用(客戶端從伺服器收到的也是同一套)。 */
	public static RegistryAccess registries() {
		return registries;
	}
}
