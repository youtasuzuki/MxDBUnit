package twowaysql.implementation;

import java.math.BigDecimal;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.mendix.core.Core;
import com.mendix.systemwideinterfaces.core.meta.IMetaObject;
import com.mendix.systemwideinterfaces.core.meta.IMetaPrimitive;

public class SqlEntityValidator {

	public static final String LABEL_OK = "OK      : ";
	public static final String LABEL_WARNING = "WARNING : ";
	public static final String LABEL_ERROR = "ERROR   : ";

	/** Pseudo class name for columns converted to java.util.Date by readColumnValue()/toMendixValue(). */
	private static final String CONVERTED_DATE = "java.util.Date";

	/**
	 * Checks whether the SQL result columns can be read into the attributes of the return entity,
	 * using only ResultSetMetaData (works even when the result has 0 rows).
	 *
	 * Matching rule: column label vs attribute name, case-insensitive, no other normalization
	 * (same as readToMendixObject()).
	 *
	 * Type rule: the Java class that readColumnValue()/toMendixValue() would pass to
	 * IMendixObject.setValue() must be assignable to the class the attribute requires.
	 *
	 * Output: one line per item.
	 *   ERROR   : name matches but setValue() would fail
	 *   WARNING : column only in SQL / attribute only in entity / cannot be fully verified
	 *   OK      : name and type match
	 */
	public static String validateSqlResultAndEntity(ResultSetMetaData rmd, String returnEntityType) {
		List<String> lines = new ArrayList<>();

		if (FakeMendixObject.class.getName().equals(returnEntityType)) {
			//return LABEL_OK + "Return type is FakeMendixObject; entity validation skipped.";
			return null;
		}

		IMetaObject metaObject = Core.getMetaObject(returnEntityType);
		if (metaObject == null) {
			return LABEL_ERROR + "Entity '" + returnEntityType + "' does not exist.";
		}

		// Entity attributes keyed by lower-case name (declaration order kept)
		Map<String, IMetaPrimitive> attributes = new LinkedHashMap<>();
		for (IMetaPrimitive primitive : metaObject.getMetaPrimitives()) {
			attributes.put(primitive.getName().toLowerCase(), primitive);
		}

		Set<String> matchedAttributes = new HashSet<>();
		Set<String> seenColumns = new HashSet<>();

		try {
			int columnCount = rmd.getColumnCount();
			for (int i = 1; i <= columnCount; i++) {
				String column = rmd.getColumnLabel(i);
				String key = column.toLowerCase();
				String sqlTypeDesc = describeSqlType(rmd, i);

				if (!seenColumns.add(key)) {
					lines.add(LABEL_WARNING + "Column '" + column + "' (" + sqlTypeDesc
							+ ") is duplicated in SQL result (case-insensitive). The last one overwrites the value.");
					continue;
				}

				IMetaPrimitive attr = attributes.get(key);
				if (attr == null) {
					lines.add(LABEL_WARNING + "Column '" + column + "' (" + sqlTypeDesc
							+ ") exists in SQL result but not in entity '" + returnEntityType + "'.");
					continue;
				}
				matchedAttributes.add(key);

				String valueClass = effectiveValueClass(rmd, i);
				String pair = "Column '" + column + "' (" + sqlTypeDesc + " -> " + valueClass
						+ ") -> Attribute '" + attr.getName() + "' (" + attr.getType() + ")";

				if (attr.isVirtual()) {
					lines.add(LABEL_ERROR + pair + ": attribute is calculated (virtual) and cannot be set.");
					continue;
				}

				String result = checkCompatibility(attr, valueClass);
				if (result == null) {
					//lines.add(LABEL_OK + pair);
				} else if (result.startsWith(LABEL_WARNING)) {
					lines.add(LABEL_WARNING + pair + ": " + result.substring(LABEL_WARNING.length()));
				} else {
					lines.add(LABEL_ERROR + pair + ": " + result);
				}
			}
		} catch (SQLException e) {
			lines.add(LABEL_ERROR + "Failed to read ResultSetMetaData: " + e.getMessage());
			return String.join("\r\n", lines);
		}

		// Attributes that exist only in the entity
		for (Map.Entry<String, IMetaPrimitive> e : attributes.entrySet()) {
			if (matchedAttributes.contains(e.getKey()))
				continue;
			IMetaPrimitive attr = e.getValue();
			if (attr.isVirtual())
				continue; // calculated attributes are never expected in SQL
			lines.add(LABEL_WARNING + "Attribute '" + attr.getName() + "' (" + attr.getType()
					+ ") exists in entity '" + returnEntityType + "' but not in SQL result.");
		}

		return String.join("\r\n", lines);
	}

	/**
	 * Java class name of the value passed to setValue().
	 * Mirrors the branches of readColumnValue(): date/time types handled there are converted
	 * to java.util.Date by toMendixValue(); everything else is rset.getObject(i).
	 * Keep in sync with readColumnValue().
	 */
	private static String effectiveValueClass(ResultSetMetaData rmd, int i) throws SQLException {
		int type = rmd.getColumnType(i);
		String typeName = rmd.getColumnTypeName(i);
		if (type == -101 /* OracleTypes.TIMESTAMPTZ */
				|| type == Types.TIMESTAMP_WITH_TIMEZONE
				|| "timestamptz".equalsIgnoreCase(typeName)
				|| type == -102 /* OracleTypes.TIMESTAMPLTZ */
				|| type == Types.TIMESTAMP
				|| type == Types.DATE) {
			return CONVERTED_DATE;
		}
		String className = rmd.getColumnClassName(i);
		return className == null ? "unknown" : className;
	}

	/**
	 * @return null if OK, "WARNING : reason" for a warning, otherwise the error reason.
	 */
	private static String checkCompatibility(IMetaPrimitive attr, String valueClassName) {
		Class<?> required;
		switch (attr.getType()) {
		case String:
		case HashString:
		case Enum:
			required = String.class;
			break;
		case Integer:
			required = Integer.class;
			break;
		case Long:
		case AutoNumber:
			required = Long.class;
			break;
		case Decimal:
			required = BigDecimal.class;
			break;
		case Boolean:
			required = Boolean.class;
			break;
		case DateTime:
			required = Date.class;
			break;
		case Binary:
			required = byte[].class;
			break;
		default:
			return "unsupported attribute type.";
		}

		Class<?> valueClass = loadClass(valueClassName);
		if (valueClass == null) {
			return LABEL_WARNING + "value class '" + valueClassName
					+ "' cannot be resolved; compatibility cannot be verified (" + required.getName() + " required).";
		}
		if (!required.isAssignableFrom(valueClass)) {
			return required.getName() + " required (use CAST in SQL or change the attribute type).";
		}
		if (attr.getType() == IMetaPrimitive.PrimitiveType.Enum) {
			return LABEL_WARNING + "value must match an enumeration key at runtime.";
		}
		return null;
	}

	private static Class<?> loadClass(String name) {
		if ("[B".equals(name) || "byte[]".equals(name))
			return byte[].class;
		try {
			ClassLoader cl = Thread.currentThread().getContextClassLoader();
			return Class.forName(name, false, cl != null ? cl : SqlEntityValidator.class.getClassLoader());
		} catch (ClassNotFoundException | LinkageError e) {
			return null;
		}
	}

	/** e.g. "varchar(50)", "numeric(10,2)", "int4" */
	private static String describeSqlType(ResultSetMetaData rmd, int i) throws SQLException {
		String name = rmd.getColumnTypeName(i);
		int t = rmd.getColumnType(i);
		int p = rmd.getPrecision(i);
		if (t == Types.NUMERIC || t == Types.DECIMAL) {
			return name + "(" + p + "," + rmd.getScale(i) + ")";
		}
		if ((t == Types.CHAR || t == Types.VARCHAR || t == Types.NCHAR || t == Types.NVARCHAR)
				&& p > 0 && p < Integer.MAX_VALUE) {
			return name + "(" + p + ")";
		}
		return name;
	}
}
