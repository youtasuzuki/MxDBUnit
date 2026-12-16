package mxdbunit.integration;

import java.lang.reflect.Method;
import java.sql.Connection;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;

import com.mendix.core.Core;
import com.mendix.logging.ILogNode;
import com.mendix.systemwideinterfaces.core.IContext;

/**
* A bridge class that eliminates compile-time dependencies on the TwoWaySQL module
* and handles external database connections and transaction control via dynamic reflection.
 */
public class ExtDbBridge {

	public static final ILogNode logger = Core.getLogger("MxDBUnit");

	private static final String TM_CLASS = "twowaysql.integration.ExtDataSourceTransactionManager";
	private static final String BINDER_CLASS = "twowaysql.integration.ExtDataSourceBinder";

	// Time zone adjustment flag constants for TwoWaySQL
	public static final long EXDS_WO_PRAM_TZ_ADJST = 1L;
	public static final long EXDS_WO_RSLT_TZ_ADJST = 2L;

	// Maintains an independent connection map for each thread (to handle concurrent execution).
	private static final ThreadLocal<Map<String, Connection>> threadConnectionMap = ThreadLocal
			.withInitial(HashMap::new);

	/**
	* Check if the TwoWaySQL module exists within the project.
	*/
	public static boolean isTwoWaySqlAvailable() {
		try {
			Class.forName(TM_CLASS);
			return true;
		} catch (ClassNotFoundException e) {
			return false;
		}
	}

	/**
	 * Retrieve the `options` bit flags of an external data source (via reflection)
	 */
	public static long getExtDataSourceOptions(String dsName) {
		if (!isTwoWaySqlAvailable()) {
			return 0L;
		}
		try {
			Class<?> binderClazz = Class.forName(BINDER_CLASS);
			Method method = binderClazz.getMethod("getExtDataSourceOptions", String.class);
			Long options = (Long) method.invoke(null, dsName);
			return (options != null) ? options : 0L;
		} catch (Exception e) {
			logger.warn("[MxDBUnit] Failed to get ExtDataSourceOptions for DS: " + dsName, e);
			return 0L;
		}
	}

	/**
	 * Retrieve the ZoneId from the external data source (falls back to the system default if not set)
	 */
	public static ZoneId getExtDataSourceZoneId(String dsName) {
		if (!isTwoWaySqlAvailable()) {
			return ZoneId.systemDefault();
		}
		try {
			Class<?> binderClazz = Class.forName(BINDER_CLASS);
			Method method = binderClazz.getMethod("getExtDataSourceZoneId", String.class);
			ZoneId zoneId = (ZoneId) method.invoke(null, dsName);
			return (zoneId != null) ? zoneId : ZoneId.systemDefault();
		} catch (Exception e) {
			logger.warn("[MxDBUnit] Failed to get ExtDataSourceZoneId for DS: " + dsName, e);
			return ZoneId.systemDefault();
		}
	}

	/**
	* Retrieve the effective time zone for parameter binding (during INSERT)
	* If EXDS_WO_PRAM_TZ_ADJST(1) is disabled, use UTC; if enabled, use dsZoneId
	*/
	public static ZoneId getEffectiveParamZoneId(String dsName) {
		long options = getExtDataSourceOptions(dsName);
		return ((options & EXDS_WO_PRAM_TZ_ADJST) == 0L)
				? ZoneOffset.UTC
				: getExtDataSourceZoneId(dsName);
	}

	/**
	* Retrieve the effective time zone for result retrieval (SELECT) operations.
	* If EXDS_WO_RSLT_TZ_ADJST(2) is disabled, use UTC; if enabled, use dsZoneId.
	*/
	public static ZoneId getEffectiveResultZoneId(String dsName) {
		long options = getExtDataSourceOptions(dsName);
		return ((options & EXDS_WO_RSLT_TZ_ADJST) == 0L)
				? ZoneOffset.UTC
				: getExtDataSourceZoneId(dsName);
	}

	public static Connection getTestConnection(IContext context, String dsName) throws Exception {
		ensureTwoWaySqlAvailable();

		Map<String, Connection> connMap = threadConnectionMap.get();

		// 1. If a valid, already-acquired connection exists in ThreadLocal, reuse it immediately.
		Connection existingConn = connMap.get(dsName);
		if (existingConn != null && !existingConn.isClosed()) {
			if (logger.isDebugEnabled()) {
				logger.debug("[MxDBUnit] Reusing existing connection for DS: " + dsName);
			}
			return existingConn;
		}

		// 2. Call with dsName = null to start transactions for all data sources that have not yet started.
		if (getExtDbRollbackMode()) {
			Class<?> tmClazz = Class.forName(TM_CLASS);
			Method startTranMethod = tmClazz.getMethod("startTransaction", IContext.class, String.class);
			startTranMethod.invoke(null, context, null);
		} else {
			logger.warn("[MxDBUnit] ExtDbRollbackMode is false; skipping transaction start for DS: " + dsName);
		}

		// 3. Obtain a connection from ExtDataSourceBinder.
		Class<?> binderClazz = Class.forName(BINDER_CLASS);
		Method getExtDsMethod = binderClazz.getMethod("getExtDataSource", String.class);
		Object dsWrapper = getExtDsMethod.invoke(null, dsName);
		if (dsWrapper == null) {
			throw new IllegalArgumentException("[MxDBUnit] External DataSource not found: " + dsName);
		}

		Method getConnMethod = dsWrapper.getClass().getMethod("getConnection", IContext.class);
		Connection conn = (Connection) getConnMethod.invoke(dsWrapper, context);

		// 4. Set the acquired ExtConnectionWrapper to "Test Mode."
		if (getExtDbRollbackMode()) {
			Method setTestModeMethod = conn.getClass().getMethod("setTestMode", boolean.class);
			setTestModeMethod.invoke(conn, true);
			if (logger.isDebugEnabled()) {
				logger.debug("[MxDBUnit] Successfully set testMode=true for DS: " + dsName);
			}
		} else {
			logger.warn("[MxDBUnit] ExtDbRollbackMode is false; skipping set Test Mode for Connection DS: " + dsName);
		}

		// 5. Cache the result in a ThreadLocal and return it.
		connMap.put(dsName, conn);
		return conn;
	}

	/**
	* Cleanup all connections obtained in the current thread.
	*/
	public static void cleanupAllThreadConnections() {
		Map<String, Connection> connMap = threadConnectionMap.get();
		if (connMap == null || connMap.isEmpty()) {
			return;
		}

		for (Map.Entry<String, Connection> entry : connMap.entrySet()) {
			Connection oldConn = entry.getValue();
			if (oldConn != null) {
				try {
					if (getExtDbRollbackMode()) {
						// 1. Disable test mode (remove NOP guard)
						Method setTestMode = oldConn.getClass().getMethod("setTestMode", boolean.class);
						setTestMode.invoke(oldConn, false);

						// 2. Perform an explicit physical rollback.
						oldConn.rollback();

						// 3. Restoration to original condition and physical closure.
						Method closeConn = oldConn.getClass().getMethod("closeConnection");
						closeConn.invoke(oldConn);
						logger.info("[MxDBUnit] Forced rollback & close completed for DS: " + entry.getKey());
					} else {
						oldConn.commit();

						Method close = oldConn.getClass().getMethod("close");
						close.invoke(oldConn);
						logger.warn("[MxDBUnit] Forced commit & close completed for DS: " + entry.getKey());
					}
				} catch (Exception e) {
					logger.error("[MxDBUnit] Failed to cleanup connection for DS: " + entry.getKey(), e);
				}
			}
		}

		connMap.clear();
		threadConnectionMap.remove();
		if (logger.isDebugEnabled()) {
			logger.debug("[MxDBUnit] finish cleanupAllThreadConnections");
		}
	}

	private static void ensureTwoWaySqlAvailable() throws ClassNotFoundException {
		if (!isTwoWaySqlAvailable()) {
			throw new ClassNotFoundException(
					"[MxDBUnit Error] External DB feature requires TwoWaySQL module, but class " + TM_CLASS
							+ " was not found.");
		}
	}

	private static final ThreadLocal<Boolean> extDbRollbackMode = ThreadLocal.withInitial(() -> true);

	public static boolean setExtDbRollbackMode(Boolean _extDbRollbackMode) throws Exception {
		boolean previousMode = extDbRollbackMode.get();
		extDbRollbackMode.set(_extDbRollbackMode);
		return previousMode;
	}

	public static Boolean getExtDbRollbackMode() {
		return extDbRollbackMode.get();
	}
}