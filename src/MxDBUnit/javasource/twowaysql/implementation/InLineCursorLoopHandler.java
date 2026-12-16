package twowaysql.implementation;

import java.lang.ref.Cleaner;
import java.util.Map;
import java.util.UUID;

import com.mendix.core.Core;
import com.mendix.logging.ILogNode;
import com.mendix.systemwideinterfaces.MendixRuntimeException;
import com.mendix.systemwideinterfaces.core.IContext;
import com.mendix.systemwideinterfaces.core.IMendixObject;

public class InLineCursorLoopHandler {
	private static final Cleaner cleaner = Cleaner.create();
	private static final ILogNode logger = Core.getLogger("TwoWaySql");

	// 1. クリーンアップ処理専用の static 内部クラス（親クラスへの参照を持たせない）
	private static class State implements Runnable {
		private TwoWaySqlExecutor twoWaySqlExecutor;

		@Override
		public void run() {
			if (twoWaySqlExecutor != null) {
				try {
					twoWaySqlExecutor.closeInLineCursor();
					twoWaySqlExecutor = null;
					logger.warn("InLineCursorLoopHandler cleaned up without being closed. Cursor was closed.");
				} catch (Exception e) {
					logger.error("Failed to close inline cursor during cleanup.", e);
				}
			}
		}
	}

	private final State state;
	private final Cleaner.Cleanable cleanable;

	public InLineCursorLoopHandler() {
		this.state = new State();
		// 2. this（監視対象）と state（thisを参照しないアクション）を紐付け
		this.cleanable = cleaner.register(this, state);
	}

	public static String createInLineCursorLoopHandler(IContext context, String twoWaySQLFileName,
			IMendixObject parameter) throws Exception {
		InLineCursorLoopHandler handler = new InLineCursorLoopHandler();

		UUID uuid = UUID.randomUUID();
		String fetchHandle = uuid.toString();
		@SuppressWarnings("unchecked")
		Map<String, InLineCursorLoopHandler> handlers = (Map<String, InLineCursorLoopHandler>) context.getData()
				.get(InLineCursorLoopHandler.class.getName());
		if (handlers == null) {
			handlers = new java.util.WeakHashMap<String, InLineCursorLoopHandler>();
			context.getData().put(InLineCursorLoopHandler.class.getName(), handlers);
		}

		// 3. state 経由で executor を保持・操作する
		TwoWaySqlExecutor executor = new TwoWaySqlExecutor();
		handler.state.twoWaySqlExecutor = executor;
		executor.openInLineCursor(context, twoWaySQLFileName, parameter);

		handlers.put(fetchHandle, handler);
		return fetchHandle;
	}

	public static InLineCursorLoopHandler getInLineCursorLoopHandler(IContext context, String cursorHandle) {
		@SuppressWarnings("unchecked")
		Map<String, InLineCursorLoopHandler> handlers = (Map<String, InLineCursorLoopHandler>) context.getData()
				.get(InLineCursorLoopHandler.class.getName());
		if (handlers == null) {
			throw new MendixRuntimeException("InLineCursorLoopHandler not found for handle: " + cursorHandle);
		}
		InLineCursorLoopHandler handler = handlers.get(cursorHandle);
		if (handler == null) {
			throw new MendixRuntimeException("InLineCursorLoopHandler not found for handle: " + cursorHandle);
		}
		return handler;
	}

	public static boolean closeInLineCursorLoopHandler(IContext context, String cursorHandle) throws Exception {
		@SuppressWarnings("unchecked")
		Map<String, InLineCursorLoopHandler> handlers = (Map<String, InLineCursorLoopHandler>) context.getData()
				.get(InLineCursorLoopHandler.class.getName());
		if (handlers == null) {
			return false;
		}
		InLineCursorLoopHandler handler = handlers.get(cursorHandle);
		if (handler == null) {
			return false;
		}

		// 4. 明示的にクローズする際は cleanable.clean() を呼ぶ
		// （内部で State.run() が1回だけ実行され、Cleaner の監視リストからも解除される）
		if (handler.state.twoWaySqlExecutor != null) {
			handler.state.twoWaySqlExecutor.closeInLineCursor();
			handler.state.twoWaySqlExecutor = null;
		}
		handler.cleanable.clean();

		handlers.remove(cursorHandle);
		return true;
	}

	public IMendixObject getNext(IContext context, String cursorHandle, String resultEntityType) throws Exception {
		// state 経由でアクセス
		return this.state.twoWaySqlExecutor.readNextInLineCursor(context, resultEntityType);
	}
}
