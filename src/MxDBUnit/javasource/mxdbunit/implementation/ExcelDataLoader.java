package mxdbunit.implementation;

import java.io.File;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.xssf.eventusermodel.XSSFReader;

import com.mendix.core.Core;
import com.mendix.logging.ILogNode;
import com.mendix.systemwideinterfaces.MendixRuntimeException;
import com.mendix.systemwideinterfaces.core.IContext;
import com.mendix.systemwideinterfaces.core.IMendixObject;

import communitycommons.actions.deleteAll;
import mxdbunit.integration.ExtDbBridge;

public class ExcelDataLoader {
	public static final String DS_SEP = "|";
	public static final String DS_SEP_REGEXP = "\\|";
	public static final String SUB_TEST_CASE_HEADER = "SubCaseId";
	public static final ILogNode logger = Core.getLogger("MxDBUnit");
	// Cache for external table column types
	private static final Map<String, Map<String, Integer>> columnTypeCache = new HashMap<>();

	public static long loadAll(IContext context, String excelFilePath, String timeZoneId,
			IdentityResolver identityResolver, boolean doClean, String subCaseId)
			throws Exception {

		// Perform lazy rollback and batch disposal of the previous external DB connection at the start of the test.
		Boolean extDbCleaned = (Boolean) context.getData().get("ExtDbCleaned");
		if (extDbCleaned == null) {
			ExtDbBridge.cleanupAllThreadConnections();
			context.getData().put("ExtDbCleaned", Boolean.TRUE);
		}
		final String[] currentSheetName = new String[1];
		final String[] currentEntityType = new String[1];
		final String[] currentDsName = new String[1];
		final String[] currentTableName = new String[1];
		final boolean[] isExternalDb = new boolean[1];
		final List<String> extColumnNames = new ArrayList<>();
		final List<IMendixObject> commitBuffer = new ArrayList<>();
		Map<String, List<IMendixObject>> nonPersistentEntityObjects = (Map<String, List<IMendixObject>>) context
				.getData()
				.get("NonPersistentEntityObjects");
		if (nonPersistentEntityObjects == null) {
			nonPersistentEntityObjects = new HashMap<>();
			context.getData().put("NonPersistentEntityObjects", nonPersistentEntityObjects);
		}
		final Map<String, List<IMendixObject>> npeMap = nonPersistentEntityObjects;

		String replacedFilePath = convertPath(excelFilePath);
		File excelFile = new File(replacedFilePath);
		OPCPackage pkg = OPCPackageCache.getOPCPackage(excelFile);
		loadAliases(context, pkg, excelFile.getAbsolutePath());
		if (doClean) {
			cleanTargetEntities(context, pkg);
			cleanExternalTables(context, pkg);
		}

		XssfExcelReader.RowProcessor rowProcessor = new XssfExcelRowProcessor() {
			@Override
			public void processRow(int rowIndex, Map<String, String> rowData) throws Exception {
				if (rowIndex == 1) {
					if (isExternalDb[0]) {
						extColumnNames.clear();
						for (String colVal : rowData.values()) {
							if (!SUB_TEST_CASE_HEADER.equalsIgnoreCase(colVal)) {
								extColumnNames.add(colVal);
							}
						}
						setupColumnNameMap(rowData);
					} else {
						setupColumnNameMap(rowData);
					}
					return;
				}
				// Create a map that converts column identifiers (A, B...) into header names (*USER_ID, NAME...).
				Map<String, String> formattedRow = new HashMap<>();
				for (Map.Entry<String, String> entry : rowData.entrySet()) {
					String header = getHeaderName(entry.getKey()); // Example: "A" -> "*USER_ID"
					if (header != null) {
						formattedRow.put(header, entry.getValue());
					}
				}
				// Row filtering by SubCase ID (skipping non-matching rows)
				if (!shouldProcessRow(subCaseId, formattedRow, currentSheetName[0])) {
					return;
				}
				// Remove the SubCaseId column from rowData for createIMendixObject
				String subCaseColKey = getColumnName(SUB_TEST_CASE_HEADER);
				if (subCaseColKey != null) {
					rowData.remove(subCaseColKey);
				}
				if (isExternalDb[0]) {
					executeExtDbInsert(context, currentDsName[0], currentTableName[0], extColumnNames,
							formattedRow);
				} else {
					IMendixObject obj = createIMendixObject(
							context, currentEntityType[0], rowData, timeZoneId, identityResolver, rowIndex);
					if (!obj.getMetaObject().isPersistable()) {
						// Add to the list of non-persistent entity object maps in the context.
						npeMap.computeIfAbsent(currentEntityType[0], k -> new ArrayList<>()).add(obj);
					}
					commitBuffer.add(obj);
					if (commitBuffer.size() >= 100) {
						Core.commit(context, commitBuffer);
						commitBuffer.clear();
					}
				}
			}
		};
		final long loadedSheetsCount[] = new long[1];
		XssfExcelReader.readAllSheets(
				pkg,
				// Sheet Evaluation (SheetFilter)
				sheetName -> {
					if (!isTargetSheet(sheetName)) {
						return false;
					}
					loadedSheetsCount[0]++;
					currentSheetName[0] = sheetName;
					if (isExternal(sheetName)) {
						isExternalDb[0] = true;
						String[] parts = sheetName.split(DS_SEP_REGEXP, 2);
						currentDsName[0] = parts[0];
						currentTableName[0] = resolveAlias(context, parts[1]);
						return true;
					} else {
						isExternalDb[0] = false;
						String originalEntityName = resolveAlias(context, sheetName);
						currentEntityType[0] = resolveEntityType(originalEntityName);
						if (currentEntityType[0] == null) {
							throw new MendixRuntimeException(
									"[MxDBUnit Error] Could not resolve Mendix Entity for sheet: '" + sheetName +
											"' (Resolved Name: '" + originalEntityName
											+ "'). Please check entity existence or #Alias definition.");
						}
						return true;
					}
				},
				rowProcessor);

		if (!commitBuffer.isEmpty()) {
			Core.commit(context, commitBuffer);
			commitBuffer.clear();
		}
		return loadedSheetsCount[0];
	}

	private static String resolveEntityType(String sheetName) {
		// Use the EntityResolver to resolve the full Mendix entity name from the sheet name.
		return EntityResolver.resolve(sheetName);
	}

	private static void cleanTargetEntities(IContext context, OPCPackage pkg) throws Exception {
		Set<String> deletedEntities = (Set) context.getData().get("DeletedEntities");
		if (deletedEntities == null) {
			deletedEntities = new HashSet<>();
			context.getData().put("DeletedEntities", deletedEntities);
		}
		List<String> targetEntities = getTargetEntitiesInOrder(context, pkg);
		// Perform deletion in reverse order (child to parent), taking dependencies into account.
		Collections.reverse(targetEntities);
		for (String entityType : targetEntities) {
			if (!Core.getMetaObject(entityType).isPersistable()) {
				logger.debug("Entity {" + entityType + "} is not persistable. Skipping deletion.");
				continue; // Skip if not persistable
			}
			if (isExternal(entityType)) {
				logger.debug("Entity {" + entityType + "} is external. Skipping deletion.");
				continue; // Skip if external
			}
			if (deletedEntities.contains(entityType)) {
				logger.warn("Entity {" + entityType + "} has already been deleted. Skipping deletion.");
				continue; // Skip if already deleted
			}
			new deleteAll(context, entityType).executeAction();
			deletedEntities.add(entityType);
		}
	}

	private static void cleanExternalTables(IContext context, OPCPackage pkg) throws Exception {
		Set<String> deletedExtTables = (Set<String>) context.getData().get("DeletedExtTables");
		if (deletedExtTables == null) {
			deletedExtTables = new HashSet<>();
			context.getData().put("DeletedExtTables", deletedExtTables);
		}
		// Extract sheets in Excel linked to an external database (DSName:TableName) and sort them in reverse order (Child -> Parent).
		List<String> extTargets = getExternalTargetsInOrder(pkg);
		Collections.reverse(extTargets);
		for (String target : extTargets) {
			if (deletedExtTables.contains(target)) {
				logger.warn("External table {" + target + "} has already been cleaned in this test context. Skipping.");
				continue;
			}
			String[] parts = target.split(DS_SEP_REGEXP, 2);
			String dsName = parts[0];
			String aliasTableName = parts[1];

			// A1 If an override exists, prioritize it; otherwise, use the table name derived from the sheet name.
			String originalTableName = resolveAlias(context, aliasTableName);
			// Execute DELETE using a connection within the same transaction space.
			Connection conn = ExtDbBridge.getTestConnection(context, dsName);
			try (Statement stmt = conn.createStatement()) {
				stmt.executeUpdate("DELETE FROM \"" + originalTableName + "\"");
				logger.info("Cleaned external table [" + dsName + ":" + originalTableName + "] via DELETE FROM");
			}
			deletedExtTables.add(target);
		}
	}

	private static List<String> getTargetEntitiesInOrder(IContext context, OPCPackage pkg) throws Exception {
		List<String> entities = new ArrayList<>();
		XSSFReader reader = new XSSFReader(pkg);
		XSSFReader.SheetIterator sheets = (XSSFReader.SheetIterator) reader.getSheetsData();
		while (sheets.hasNext()) {
			sheets.next();
			String rawSheetName = sheets.getSheetName();
			// Include assertion sheets in the items to be deleted.
			String sheetName = rawSheetName.startsWith("=") ? rawSheetName.substring(1) : rawSheetName;
			if (!isExternal(sheetName) && isTargetSheet(sheetName)) {
				String originalEntityName = resolveAlias(context, sheetName);
				String entityType = EntityResolver.resolve(originalEntityName);
				if (entityType != null && !entities.contains(entityType)) {
					entities.add(entityType);
				}
			}
		}
		return entities;
	}

	private static List<String> getExternalTargetsInOrder(OPCPackage pkg) throws Exception {
		List<String> targets = new ArrayList<>();
		XSSFReader reader = new XSSFReader(pkg);
		XSSFReader.SheetIterator sheets = (XSSFReader.SheetIterator) reader.getSheetsData();
		while (sheets.hasNext()) {
			sheets.next(); // It simply opens the stream without parsing the internal XML.
			String rawSheetName = sheets.getSheetName();
			// Include assertion sheets in the items to be deleted.
			String targetName = rawSheetName.startsWith("=") ? rawSheetName.substring(1) : rawSheetName;
			if (isExternal(targetName) && !targets.contains(targetName)) {
				targets.add(targetName);
			}
		}
		return targets;
	}

	private static void executeExtDbInsert(IContext context, String dsName, String tableName,
			List<String> columns, Map<String, String> formattedRow) throws Exception {

		Connection conn = ExtDbBridge.getTestConnection(context, dsName);
		// If the column type for each table is not in the cache, it will be retrieved from the database.
		String cacheKey = dsName + DS_SEP + tableName;
		Map<String, Integer> columnTypes = columnTypeCache.computeIfAbsent(
				cacheKey,
				k -> {
					try {
						return getColumnTypes(conn, tableName);
					} catch (Exception e) {
						throw new RuntimeException("Failed to get metadata for table: " + tableName, e);
					}
				});
		StringBuilder sql = new StringBuilder("INSERT INTO \"").append(tableName).append("\" (");
		StringBuilder placeholders = new StringBuilder();

		for (int i = 0; i < columns.size(); i++) {
			if (i > 0) {
				sql.append(", ");
				placeholders.append(", ");
			}
			sql.append("\"").append(columns.get(i)).append("\"");
			placeholders.append("?");
		}
		sql.append(") VALUES (").append(placeholders).append(")");

		List<Object> params = new ArrayList<Object>();
		try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
			for (int i = 0; i < columns.size(); i++) {
				String colName = columns.get(i);
				String val = getValueFromRowData(formattedRow, colName);
				int sqlType = columnTypes.getOrDefault(colName.toUpperCase(), java.sql.Types.VARCHAR);

				try {
					if (val == null || val.trim().isEmpty()) {
						ps.setNull(i + 1, sqlType);
						params.add(null);
					} else {
						Object convertedVal = parseValueBySqlType(val, sqlType, context, dsName);
						ps.setObject(i + 1, convertedVal, sqlType);
						params.add(convertedVal);
					}
				} catch (Exception e) {
					throw new MendixRuntimeException(
							String.format(
									"[MxDBUnit] Failed to parse value for column '%s' (Table: '%s', Type Code: %d, Raw Value: '%s')",
									colName, tableName, sqlType, val),
							e);
				}
			}
			ps.executeUpdate();
		} catch (Exception e) {
			throw new MendixRuntimeException("Ext DB insert error : " + sql.toString() + " : " + params, e);
		}
	}

	/**
	 * Retrieve the value from `rowData` (where keys may be in the format `*col` or `pk:col`) using the cleaned column name.
	 */
	private static String getValueFromRowData(Map<String, String> rowData, String cleanColName) {
		// 1. Testing whether an exact match can be obtained.
		if (rowData.containsKey(cleanColName)) {
			return rowData.get(cleanColName);
		}
		// 2. Search for a match with the key name after removing annotations (such as * or pk:).
		for (Map.Entry<String, String> entry : rowData.entrySet()) {
			String cleanKey = DataSetAssertor.cleanHeaderName(entry.getKey());
			if (cleanKey.equalsIgnoreCase(cleanColName)) {
				return entry.getValue();
			}
		}
		return null;
	}

	/**
	 * A helper for retrieving table column type information from metadata.
	 */
	private static Map<String, Integer> getColumnTypes(Connection conn, String tableName) throws Exception {
		Map<String, Integer> typeMap = new HashMap<>();
		// Retrieve only metadata with an empty search
		String query = "SELECT * FROM \"" + tableName + "\" WHERE 1 = 0";
		try (PreparedStatement ps = conn.prepareStatement(query);
				java.sql.ResultSet rs = ps.executeQuery()) {
			java.sql.ResultSetMetaData meta = rs.getMetaData();
			for (int i = 1; i <= meta.getColumnCount(); i++) {
				typeMap.put(meta.getColumnName(i).toUpperCase(), meta.getColumnType(i));
			}
		}
		return typeMap;
	}

	private static Object parseValueBySqlType(String val, int sqlType, IContext context, String dsName) {
		if (val == null || val.trim().isEmpty()) {
			return null;
		}
		String trimmed = val.trim();

		switch (sqlType) {
		case java.sql.Types.INTEGER:
		case java.sql.Types.SMALLINT:
		case java.sql.Types.TINYINT:
			return Integer.parseInt(trimmed);
		case java.sql.Types.BIGINT:
			return Long.parseLong(trimmed);
		case java.sql.Types.DECIMAL:
		case java.sql.Types.NUMERIC:
			return new java.math.BigDecimal(trimmed);
		case java.sql.Types.FLOAT:
		case java.sql.Types.DOUBLE:
			return Double.parseDouble(trimmed);
		case java.sql.Types.BOOLEAN:
		case java.sql.Types.BIT:
			return Boolean.parseBoolean(trimmed) || "1".equals(trimmed);

		case java.sql.Types.DATE: {
			ZoneId zoneId = TimeZoneResolver.getTimeZone(context).toZoneId();
			java.util.Date parsedDate = XssfExcelRowProcessor.parseIso8601(trimmed, zoneId);
			return new java.sql.Date(parsedDate.getTime());
		}
		case java.sql.Types.TIMESTAMP: {
			// When parsing a string without an offset (e.g., "2026-11-25 00:00:00"), the reference time zone used is `contextZoneId`.
			ZoneId contextZoneId = TimeZoneResolver.getTimeZone(context).toZoneId();
			java.util.Date parsedDate = XssfExcelRowProcessor.parseIso8601(trimmed, contextZoneId);

			// The wall-clock time zone used when writing to an external database is determined by the `EXDS_WO_PRAM_TZ_ADJST` setting in TwoWaySQL.
			ZoneId effectiveParamZone = ExtDbBridge.getEffectiveParamZoneId(dsName);
			java.time.LocalDateTime ldt = java.time.LocalDateTime.ofInstant(parsedDate.toInstant(), effectiveParamZone);
			return java.sql.Timestamp.valueOf(ldt);
		}
		case java.sql.Types.TIMESTAMP_WITH_TIMEZONE: {
			ZoneId contextZoneId = TimeZoneResolver.getTimeZone(context).toZoneId();
			java.util.Date parsedDate = XssfExcelRowProcessor.parseIso8601(trimmed, contextZoneId);
			return java.time.OffsetDateTime.ofInstant(parsedDate.toInstant(), java.time.ZoneOffset.UTC);
		}

		default:
			return trimmed;
		}
	}

	private static boolean isTargetSheet(String sheetName) {
		return !sheetName.startsWith("=") && !sheetName.startsWith("#");
	}

	public static boolean isExternal(String sheetName) {
		return sheetName.contains(DS_SEP);
	}

	public static String convertPath(String path) {
		String mxdbunitEnv = System.getProperty("MXDBUNIT") != null ? System.getProperty("MXDBUNIT") : "";
		if (mxdbunitEnv.isEmpty()) {
			mxdbunitEnv = System.getenv("MXDBUNIT") != null ? System.getenv("MXDBUNIT") : "";
		}
		String homeDir = System.getProperty("user.home") != null ? System.getProperty("user.home") : "";
		String resourcesPath = Core.getConfiguration().getResourcesPath() != null
				? Core.getConfiguration().getResourcesPath().getAbsolutePath()
				: "";
		String converted = path.replace("\\", "/").replace("$MXDBUNIT", mxdbunitEnv)
				.replace("$HOME", homeDir)
				.replace("$RESOURCES", resourcesPath);
		logger.debug("Converted excelFilePath from '" + path + "' to '" + converted + "'");
		return converted;
	}

	// Scan the '#Alias' sheet in Excel and store it in a conversion map.
	public static Map<String, String> loadAliases(IContext context, OPCPackage pkg, String currentPath)
			throws Exception {
		// Perform the check while retaining the file path and cache key of the last loaded file.
		//String currentPath = excelFile.getAbsolutePath();
		String lastLoadedPath = (String) context.getData().get("NameAliases_LoadedPath");
		Map<String, String> aliasMap = (Map<String, String>) context.getData().get("NameAliases");

		// Returns the cache if it is the same file and has already been loaded.
		if (aliasMap != null && currentPath.equals(lastLoadedPath)) {
			return aliasMap;
		}
		aliasMap = new HashMap<>();
		final Map<String, String> finalAliasMap = aliasMap;
		XssfExcelReader.readAllSheets(
				pkg,
				sheetName -> "#Alias".equalsIgnoreCase(sheetName),
				new XssfExcelRowProcessor() {
					@Override
					public void processRow(int rowIndex, Map<String, String> rowData) throws Exception {
						if (rowIndex == 1) {
							setupColumnNameMap(rowData);
							return;
						}
						String shortName = getValueFromRowData(rowData, "AliasName");
						String originalName = getValueFromRowData(rowData, "OriginalName");
						if (shortName == null || shortName.trim().isEmpty()) {
							// Type relief measure
							shortName = rowData.get("A");
							originalName = rowData.get("B");
						}
						if (shortName != null && originalName != null && !shortName.trim().isEmpty()) {
							finalAliasMap.put(shortName.trim(), originalName.trim());
						}
					}
				});

		// Save the result and the loaded file path to the context.
		context.getData().put("NameAliases", aliasMap);
		context.getData().put("NameAliases_LoadedPath", currentPath);
		return aliasMap;
	}

	// Short name -> Common method to resolve the original name
	public static String resolveAlias(IContext context, String aliasName) {
		if (aliasName == null) {
			return null;
		}
		Map<String, String> aliasMap = (Map<String, String>) context.getData().get("NameAliases");
		if (aliasMap != null && aliasMap.containsKey(aliasName.trim())) {
			return aliasMap.get(aliasName.trim());
		}
		return aliasName;
	}

	// A common helper to determine whether it matches the specified subCaseId
	public static boolean shouldProcessRow(String targetSubCase, Map<String, String> formattedRow, String sheetName) {
		boolean isSubCaseSpecified = targetSubCase != null && !targetSubCase.trim().isEmpty();
		boolean hasSubCaseHeader = formattedRow.containsKey(SUB_TEST_CASE_HEADER);
		// 1. When a parameter is specified, but the corresponding column does not exist in the Excel file
		if (isSubCaseSpecified && !hasSubCaseHeader) {
			throw new IllegalArgumentException(
					"[MxDBUnit Error] The subCaseId '" + targetSubCase + "' was specified, but the Excel sheet '"
							+ sheetName + "' does not contain the '"
							+ SUB_TEST_CASE_HEADER + "' column. Please check the header.");
		}
		// 2. When an Excel file contains a 'SubCaseId' column, even though no parameter has been specified
		if (!isSubCaseSpecified && hasSubCaseHeader) {
			throw new IllegalArgumentException(
					"[MxDBUnit Error] The Excel sheet '" + sheetName + "' contains the '" + SUB_TEST_CASE_HEADER
							+ "' column, but no subCaseId parameter was provided in the Java Action. Please specify a valid subCaseId.");
		}
		// 3. Neither exists (the conventional case involving processing of all rows)）
		if (!isSubCaseSpecified && !hasSubCaseHeader) {
			return true;
		}
		// 4. Filter evaluation when both are present
		String rowSubCase = formattedRow.get(SUB_TEST_CASE_HEADER);
		// Remove any extra columns so that they do not remain for subsequent processing (such as in `DataSetAssertor`).
		formattedRow.remove(SUB_TEST_CASE_HEADER);
		// Only rows with a blank value (in the common column) or a matching SubCase ID are to be processed.
		return "*".equals(rowSubCase.trim())
				|| rowSubCase.trim().equalsIgnoreCase(targetSubCase.trim());
	}
}
