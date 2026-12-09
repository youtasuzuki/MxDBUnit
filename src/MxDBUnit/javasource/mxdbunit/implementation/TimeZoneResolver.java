package mxdbunit.implementation;

import java.util.TimeZone;

import com.mendix.systemwideinterfaces.core.IContext;

public class TimeZoneResolver {
	private static TimeZone defaultTimeZone = TimeZone.getDefault();
	
	public static String setDefaultTimeZone(String timeZoneId) {
		String PreviousTimeZoneId = null;
		if (defaultTimeZone != null) {
			PreviousTimeZoneId = defaultTimeZone.getID();
		}
		defaultTimeZone = TimeZone.getTimeZone(timeZoneId);
		return PreviousTimeZoneId;
	}
	
	public static String setContextTimeZone(IContext context, String timeZoneId) {
		String PreviousTimeZoneId = null;
		if (context != null) {
			Object tzObj = context.getData().get("ContextTimeZone");
			if (tzObj instanceof TimeZone) {
				PreviousTimeZoneId = ((TimeZone) tzObj).getID();
			}
		}
		if (context != null && timeZoneId != null) {
			context.getData().put("ContextTimeZone", TimeZone.getTimeZone(timeZoneId));
		}
		return PreviousTimeZoneId;
	}
	
	public static TimeZone getTimeZone(IContext context) {
		if (context != null) {
			Object tzObj = context.getData().get("ContextTimeZone");
			if (tzObj instanceof TimeZone) {
				return (TimeZone) tzObj;
			}
		}
		return defaultTimeZone;
	}
}
