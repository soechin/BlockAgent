package blockagent.fake;

import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.food.FoodData;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/** 假的玩家：背包、主手與位置是真的原版物件，需要連線或鍵盤的地方覆寫掉；出手交給 {@link Clicks} 轉到 {@link FakeClient} 的各部分。 */
class FakePlayer extends LocalPlayer {
	FakeWorld world;
	Inventory items;
	FakeClient owner;
	float health;
	/** 上一個 tick 移動了多少(導航走的與按鍵走的都算)。 */
	Vec3 moved = Vec3.ZERO;

	FakePlayer() {
		super(null, null, null, null, null, null, false, null, null);
	}

	@Override
	public Level level() {
		return world;
	}

	@Override
	public Inventory getInventory() {
		return items;
	}

	@Override
	public ItemStack getMainHandItem() {
		return items.getSelectedItem();
	}

	/** 伺服器同步過來的血量。 */
	@Override
	public float getHealth() {
		return health;
	}

	/** 測試設定伺服器同步過來的血量。 */
	@Override
	public void setHealth(float health) {
		this.health = health;
	}

	/** 伺服器眼中的速度是客戶端回報的這一 tick 位移(javap 26.3 {@code ServerPlayer.getKnownMovement} 讀 {@code lastKnownClientMovement})。 */
	@Override
	public Vec3 getKnownMovement() {
		return moved;
	}

	/** 伺服器同步過來的飢餓值與飽和度(見 {@link FakeHealth})。 */
	@Override
	public FoodData getFoodData() {
		return owner.health.food;
	}

	/** 同原版(javap 26.3 {@code Player.canEat})，只是原版直接讀 {@code foodData} 欄位：這裡讀同步過來的那一份({@link #getFoodData})。 */
	@Override
	public boolean canEat(boolean canAlwaysEat) {
		return getAbilities().invulnerable || canAlwaysEat || getFoodData().needsFood();
	}

	@Override
	public boolean swing(InteractionHand hand, SwingAnimation how, boolean send) {
		return true;
	}

	/** 眼睛所在那一格的流體(原版看的是眼睛高度有沒有低於液面，這裡整格都算)。 */
	@Override
	public boolean isEyeInFluid(net.minecraft.tags.TagKey<net.minecraft.world.level.material.Fluid> fluid) {
		return world.getFluidState(BlockPos.containing(getEyePosition())).is(fluid);
	}

	/** 原版在這裡通知新手教學，需要真的 Minecraft。 */
	@Override
	public void updateTutorialInventoryAction(ItemStack carried, ItemStack clicked, net.minecraft.world.inventory.ClickAction action) {
	}

	/** 伺服器丟出背包放不下的東西(原版 {@code placeItemBackInInventory} 呼叫)：落在腳下，見 {@link FakeEntities#dropAt}。 */
	@Override
	public net.minecraft.world.entity.item.ItemEntity drop(ItemStack stack, boolean randomly, net.minecraft.util.Prediction prediction) {
		owner.entities.dropAt(stack.copy(), blockPosition());
		return null;
	}

	@Override
	public void closeContainer() {
		owner.chests.close();
	}

	/** 起跳只改速度，之後每個 tick 的位置由 {@link FakeWalking#move} 算。 */
	@Override
	public void jumpFromGround() {
		owner.walking.jump();
	}

	/** 原版問的是連線的玩家名單；這裡固定是生存模式。 */
	@Override
	public boolean isSpectator() {
		return false;
	}

	@Override
	public boolean isCreative() {
		return false;
	}

	/** 原版讀的是鍵盤輸入；視線檢查({@code CollisionContext.of})會問。 */
	@Override
	public boolean isShiftKeyDown() {
		return false;
	}

	/** 這個帳號沒有開文字過濾(原版問帳號的設定)。 */
	@Override
	public boolean isTextFilteringEnabled() {
		return false;
	}

	/**
	 * 畫面：只記住目前開著哪個畫面。換畫面照原版 {@code Gui.setScreen} 先呼叫舊畫面的 {@code removed}(告示牌編輯畫面在這時送出文字)；
	 * 沒有視窗，新畫面不排版(不呼叫 {@code init})。
	 */
	static class Screens extends net.minecraft.client.gui.Gui {
		private net.minecraft.client.gui.screens.Screen open;

		Screens() {
			super(null, null, null);
		}

		@Override
		public net.minecraft.client.gui.screens.Screen screen() {
			return open;
		}

		@Override
		public void setScreen(net.minecraft.client.gui.screens.Screen next) {
			if (open != null) open.removed();
			open = next;
		}
	}

	/** 連線：書本編輯與告示牌文字交給 {@link FakeWriting}，鐵砧改名交給 {@link FakeChests#rename}；原版自己送的其他封包(換快捷列格子、轉頭)收下不處理，會改變世界的操作都走 {@link Clicks}。 */
	static class Net extends net.minecraft.client.multiplayer.ClientPacketListener {
		FakeClient owner;

		Net() {
			super(null, null, null);
		}

		@Override
		public void send(net.minecraft.network.protocol.Packet<?> packet) {
			if (packet instanceof net.minecraft.network.protocol.game.ServerboundEditBookPacket edit) owner.writing.send(edit);
			if (packet instanceof net.minecraft.network.protocol.game.ServerboundSignUpdatePacket update) owner.writing.send(update);
			if (packet instanceof net.minecraft.network.protocol.game.ServerboundRenameItemPacket rename) owner.chests.rename(rename.getName());
		}
	}

	static class Clicks extends MultiPlayerGameMode {
		FakeClient owner;

		Clicks() {
			super(null, null);
		}

		@Override
		public InteractionResult useItemOn(LocalPlayer p, InteractionHand hand, BlockHitResult hit) {
			return owner.blocks.useItemOn(hit);
		}

		/** 手上是盾這類用了會舉著的東西、或吃喝的東西交給 {@link FakeShooting}，桶子交給 {@link FakeBlocks#useBucket}，其餘當釣竿。 */
		@Override
		public InteractionResult useItem(Player p, InteractionHand hand) {
			ItemStack held = p.getItemInHand(hand);
			if (held.has(net.minecraft.core.component.DataComponents.BLOCKS_ATTACKS) || held.has(net.minecraft.core.component.DataComponents.CONSUMABLE)) {
				return owner.shooting.useItem(hand);
			}
			if (held.getItem() instanceof net.minecraft.world.item.BucketItem) return owner.blocks.useBucket(hand);
			return owner.fishing.useItem();
		}

		@Override
		public void releaseUsingItem(Player p) {
			owner.shooting.releaseUsingItem();
		}

		@Override
		public InteractionResult interact(Player p, Entity target, net.minecraft.world.phys.EntityHitResult hit, InteractionHand hand) {
			return owner.entities.interact(target);
		}

		@Override
		public void handleContainerInput(int containerId, int slot, int button, net.minecraft.world.inventory.ContainerInput type, Player p) {
			owner.chests.click(slot, button, type);
		}

		@Override
		public void handleInventoryButtonClick(int containerId, int buttonId) {
			owner.chests.button(buttonId);
		}

		@Override
		public void attack(Player p, Entity target) {
			owner.entities.attack(target);
		}

		@Override
		public boolean startDestroyBlock(BlockPos pos, Direction face) {
			return owner.blocks.startBreak(pos);
		}

		@Override
		public boolean continueDestroyBlock(BlockPos pos, Direction face) {
			return owner.blocks.continueBreak(pos);
		}

		@Override
		public void stopDestroyBlock() {
			owner.blocks.stopBreak();
		}
	}
}
