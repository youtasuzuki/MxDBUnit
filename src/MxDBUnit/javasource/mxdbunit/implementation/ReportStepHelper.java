package mxdbunit.implementation;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

import com.mendix.systemwideinterfaces.core.IContext;

/**
 * Helper class to invoke unittesting.actions.ReportStepJava via reflection,
 * eliminating compile-time dependencies on the UnitTesting module.
 */
public class ReportStepHelper {

	private static final String REPORT_STEP_CLASS = "unittesting.actions.ReportStepJava";

	private static volatile boolean initialized = false;
	private static volatile boolean available = false;
	private static Constructor<?> constructor;
	private static Method executeActionMethod;

	private static synchronized void init() {
		if (initialized) {
			return;
		}
		try {
			Class<?> clazz = Class.forName(REPORT_STEP_CLASS);
			constructor = clazz.getConstructor(IContext.class, String.class);
			executeActionMethod = clazz.getMethod("executeAction");
			available = true;
		} catch (ClassNotFoundException | NoSuchMethodException e) {
			// UnitTesting module is not present (e.g. Mendix 11.18+ native Test Flow)
			available = false;
		} finally {
			initialized = true;
		}
	}

	/**
	 * Reports a step message via UnitTesting.ReportStepJava if available.
	 * Silently ignores any errors or when the UnitTesting module is absent.
	 */
	public static void report(IContext context, String message) {
		if (!initialized) {
			init();
		}
		if (!available) {
			return;
		}
		try {
			Object instance = constructor.newInstance(context, message);
			executeActionMethod.invoke(instance);
		} catch (Exception e) {
			// Ignore any exception from reporting
		}
	}

	/**
	 * Returns whether unittesting.actions.ReportStepJava is available in the current project.
	 */
	public static boolean isAvailable() {
		if (!initialized) {
			init();
		}
		return available;
	}
}