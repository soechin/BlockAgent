package blockagent.game.tasks;


/** 略過建構式配置原版類別的實例、讀寫它們的私有欄位：原版的世界、玩家與 {@code Minecraft} 沒有連線建不出來。 */
final class Blank {
	private Blank() {
	}

	@SuppressWarnings("unchecked")
	static <T> T blank(Class<T> type) {
		try {
			Class<?> unsafe = Class.forName("sun.misc.Unsafe");
			var field = unsafe.getDeclaredField("theUnsafe");
			field.setAccessible(true);
			return (T) unsafe.getMethod("allocateInstance", Class.class).invoke(field.get(null), type);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	/** {@code to} 在這一層類別裡還是 null 的物件欄位，填上 {@code from} 的。 */
	static void borrow(Class<?> layer, Object from, Object to) {
		try {
			for (var field : layer.getDeclaredFields()) {
				if (java.lang.reflect.Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) continue;
				field.setAccessible(true);
				if (field.get(to) == null && field.get(from) != null) field.set(to, field.get(from));
			}
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	static Object get(Class<?> owner, Object target, String name) {
		try {
			var field = owner.getDeclaredField(name);
			field.setAccessible(true);
			return field.get(target);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	static void set(Class<?> owner, Object target, String name, Object value) {
		try {
			var field = owner.getDeclaredField(name);
			field.setAccessible(true);
			field.set(target, value);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	/** 呼叫原版的私有方法。 */
	static Object call(Class<?> owner, Object target, String name, Class<?>[] types, Object... args) {
		try {
			var method = owner.getDeclaredMethod(name, types);
			method.setAccessible(true);
			return method.invoke(target, args);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}
}
