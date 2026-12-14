package vn.com.group.insurance.common.support;

import jakarta.persistence.Column;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.PersistenceException;
import jakarta.persistence.Transient;
import org.hibernate.Session;
import org.hibernate.dialect.Dialect;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import vn.com.group.insurance.common.annotation.In;
import vn.com.group.insurance.common.annotation.InOut;
import vn.com.group.insurance.common.annotation.Out;
import vn.com.group.insurance.common.annotation.ResultSet;

import java.lang.annotation.Annotation;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Blob;
import java.sql.CallableStatement;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * JPA-based stored procedure executor designed as an alternative to MirageSQL's
 * {@code SqlManager.call(String procedureName, Object parameter)}.
 *
 * <p>Supports {@link In}, {@link Out}, {@link InOut}, and {@link ResultSet} annotations on
 * parameter bean fields (or getter methods), as well as unannotated fields (defaulting to {@code IN})
 * and {@link Map} parameter objects. Executes within the active JPA transaction when present,
 * flushing pending JPA changes beforehand.</p>
 */
public class JpaStoredProcedureExecutor {

    private static final Logger log = LoggerFactory.getLogger(JpaStoredProcedureExecutor.class);

    private static final Map<Class<?>, BeanMeta> BEAN_META_CACHE = new ConcurrentHashMap<>();

    private final EntityManager entityManager;
    private final boolean needsParameterForResultSet;

    public JpaStoredProcedureExecutor(EntityManager entityManager) {
        if (entityManager == null) {
            throw new IllegalArgumentException("entityManager must not be null");
        }
        this.entityManager = entityManager;
        this.needsParameterForResultSet = resolveNeedsParameterForResultSet(entityManager);
    }

    /**
     * Invokes a stored procedure without parameters.
     *
     * @param procedureName the stored procedure name (optionally schema-qualified)
     */
    public void call(String procedureName) {
        call(procedureName, null);
    }

    /**
     * Invokes a stored procedure using the given parameter bean or {@link Map}.
     *
     * <p>Any {@link Out}, {@link InOut}, or {@link ResultSet} fields on {@code parameter}
     * are populated with the outputs returned by the database.</p>
     *
     * @param procedureName the stored procedure name (optionally schema-qualified)
     * @param parameter     the parameter bean or {@link Map}, or {@code null} if none
     */
    public void call(String procedureName, Object parameter) {
        if (procedureName == null || procedureName.isBlank()) {
            throw new IllegalArgumentException("procedureName must not be null or blank");
        }

        if (entityManager.isJoinedToTransaction()) {
            entityManager.flush();
            Session session = entityManager.unwrap(Session.class);
            session.doWork(connection -> executeCall(connection, procedureName, parameter));
            return;
        }

        EntityManager scopedEm = entityManager.getEntityManagerFactory().createEntityManager();
        try {
            Session session = scopedEm.unwrap(Session.class);
            session.doWork(connection -> executeCall(connection, procedureName, parameter));
        } finally {
            if (scopedEm.isOpen()) {
                scopedEm.close();
            }
        }
    }

    private void executeCall(Connection connection, String procedureName, Object parameter) throws SQLException {
        List<BoundParam> sqlParams = new ArrayList<>();
        List<PropertyMeta> nonParamResultSets = new ArrayList<>();

        prepareParameters(parameter, sqlParams, nonParamResultSets);
        String callSql = buildCallSql(procedureName, sqlParams.size());

        if (log.isDebugEnabled()) {
            log.debug("Executing stored procedure: {}", callSql);
            logInputParameters(sqlParams);
        }

        try (CallableStatement stmt = connection.prepareCall(callSql)) {
            bindParameters(stmt, sqlParams);
            boolean hasResultSet = stmt.execute();
            handleNonParamResultSets(stmt, nonParamResultSets, parameter, hasResultSet);
            handleOutParameters(stmt, sqlParams, parameter);
        } catch (SQLException ex) {
            throw new PersistenceException(
                    "Failed to execute stored procedure [" + procedureName + "]: " + ex.getMessage(), ex);
        }
    }

    private void prepareParameters(
            Object parameter,
            List<BoundParam> sqlParams,
            List<PropertyMeta> nonParamResultSets) {
        if (parameter == null) {
            return;
        }

        if (parameter instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                Object val = entry.getValue();
                Class<?> valType = val != null ? val.getClass() : Object.class;
                String name = entry.getKey() != null ? entry.getKey().toString() : "param";
                sqlParams.add(new BoundParam(null, name, val, valType, ParamMode.IN));
            }
            return;
        }

        BeanMeta beanMeta = getBeanMeta(parameter.getClass());
        for (PropertyMeta prop : beanMeta.properties) {
            switch (prop.mode) {
                case RESULT_SET -> {
                    if (needsParameterForResultSet) {
                        sqlParams.add(new BoundParam(prop, prop.name, null, prop.type, ParamMode.RESULT_SET));
                    } else {
                        nonParamResultSets.add(prop);
                    }
                }
                case IN -> {
                    Object value = prop.getValue(parameter);
                    sqlParams.add(new BoundParam(prop, prop.name, value, prop.type, ParamMode.IN));
                }
                case OUT -> sqlParams.add(new BoundParam(prop, prop.name, null, prop.type, ParamMode.OUT));
                case IN_OUT -> {
                    Object value = prop.getValue(parameter);
                    sqlParams.add(new BoundParam(prop, prop.name, value, prop.type, ParamMode.IN_OUT));
                }
            }
        }
    }

    private String buildCallSql(String procedureName, int paramCount) {
        StringBuilder sb = new StringBuilder();
        sb.append("{call ").append(procedureName.trim()).append('(');
        for (int i = 0; i < paramCount; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append('?');
        }
        sb.append(")}");
        return sb.toString();
    }

    private void bindParameters(CallableStatement stmt, List<BoundParam> sqlParams) throws SQLException {
        for (int i = 0; i < sqlParams.size(); i++) {
            int pos = i + 1;
            BoundParam param = sqlParams.get(i);
            switch (param.mode) {
                case IN -> setInputParameter(stmt, pos, param.value, param.type, param.property);
                case OUT -> stmt.registerOutParameter(pos, resolveSqlType(param.type, param.property));
                case IN_OUT -> {
                    setInputParameter(stmt, pos, param.value, param.type, param.property);
                    stmt.registerOutParameter(pos, resolveSqlType(param.type, param.property));
                }
                case RESULT_SET -> stmt.registerOutParameter(pos, Types.REF_CURSOR);
            }
        }
    }

    private void setInputParameter(
            CallableStatement stmt,
            int position,
            Object value,
            Class<?> targetType,
            PropertyMeta property) throws SQLException {
        if (value == null) {
            stmt.setNull(position, resolveSqlType(targetType, property));
            return;
        }
        stmt.setObject(position, toJdbcValue(value, property));
    }

    private Object toJdbcValue(Object value, PropertyMeta property) {
        if (value instanceof LocalDate localDate) {
            return java.sql.Date.valueOf(localDate);
        }
        if (value instanceof LocalTime localTime) {
            return Time.valueOf(localTime);
        }
        if (value instanceof LocalDateTime localDateTime) {
            return Timestamp.valueOf(localDateTime);
        }
        if (value instanceof Instant instant) {
            return Timestamp.from(instant);
        }
        if (value instanceof OffsetDateTime offsetDateTime) {
            return Timestamp.from(offsetDateTime.toInstant());
        }
        if (value instanceof Date utilDate
                && !(value instanceof java.sql.Date)
                && !(value instanceof Time)
                && !(value instanceof Timestamp)) {
            return new Timestamp(utilDate.getTime());
        }
        if (value instanceof Enum<?> enumVal) {
            if (property != null && property.enumType == EnumType.ORDINAL) {
                return enumVal.ordinal();
            }
            return enumVal.name();
        }
        return value;
    }

    private void handleNonParamResultSets(
            CallableStatement stmt,
            List<PropertyMeta> nonParamResultSets,
            Object parameter,
            boolean initialHasResultSet) throws SQLException {
        if (parameter == null || nonParamResultSets.isEmpty()) {
            return;
        }

        boolean currentHasResultSet = initialHasResultSet;
        Iterator<PropertyMeta> iterator = nonParamResultSets.iterator();
        while (iterator.hasNext()) {
            java.sql.ResultSet rs = findNextResultSet(stmt, currentHasResultSet);
            if (rs == null) {
                break;
            }
            PropertyMeta targetProp = iterator.next();
            Object mappedValue = mapResultSet(targetProp, rs);
            targetProp.setValue(parameter, mappedValue);
            currentHasResultSet = stmt.getMoreResults();
        }
    }

    private java.sql.ResultSet findNextResultSet(CallableStatement stmt, boolean currentHasResultSet)
            throws SQLException {
        boolean hasResult = currentHasResultSet;
        while (true) {
            if (hasResult) {
                java.sql.ResultSet rs = stmt.getResultSet();
                if (rs != null) {
                    return rs;
                }
            } else if (stmt.getUpdateCount() == -1) {
                return null;
            }
            hasResult = stmt.getMoreResults();
        }
    }

    private void handleOutParameters(
            CallableStatement stmt,
            List<BoundParam> sqlParams,
            Object parameter) throws SQLException {
        if (parameter == null) {
            return;
        }

        for (int i = 0; i < sqlParams.size(); i++) {
            BoundParam param = sqlParams.get(i);
            if (param.mode == ParamMode.IN || param.property == null) {
                continue;
            }

            Object rawValue = stmt.getObject(i + 1);
            Object converted;
            if (rawValue instanceof java.sql.ResultSet rs) {
                try (rs) {
                    converted = mapResultSet(param.property, rs);
                }
            } else {
                converted = convertValue(rawValue, param.property.type, param.property);
            }

            if (converted != null || !param.property.type.isPrimitive()) {
                param.property.setValue(parameter, converted);
            }
        }
    }

    private Object mapResultSet(PropertyMeta targetProp, java.sql.ResultSet rs) throws SQLException {
        if (List.class.isAssignableFrom(targetProp.type)) {
            Class<?> elementType = targetProp.listElementType;
            if (elementType == null) {
                throw new IllegalStateException(
                        "@ResultSet List field [" + targetProp.name + "] must declare a concrete generic element type");
            }
            return mapResultSetList(elementType, rs);
        }

        if (!rs.next()) {
            return null;
        }

        ResultSetMetaData meta = rs.getMetaData();
        int columnCount = meta.getColumnCount();
        if (isSimpleType(targetProp.type)) {
            return convertValue(rs.getObject(1), targetProp.type, targetProp);
        }
        if (Map.class.isAssignableFrom(targetProp.type)) {
            return mapRowToMap(rs, meta, columnCount);
        }
        BeanMeta rowMeta = getBeanMeta(targetProp.type);
        PropertyMeta[] columnBindings = resolveColumnBindings(meta, columnCount, rowMeta);
        return mapRowToBean(rs, columnBindings, targetProp.type);
    }

    private List<Object> mapResultSetList(Class<?> elementType, java.sql.ResultSet rs) throws SQLException {
        List<Object> results = new ArrayList<>();
        ResultSetMetaData meta = rs.getMetaData();
        int columnCount = meta.getColumnCount();

        if (isSimpleType(elementType)) {
            while (rs.next()) {
                results.add(convertValue(rs.getObject(1), elementType, null));
            }
            return results;
        }

        if (Map.class.isAssignableFrom(elementType)) {
            while (rs.next()) {
                results.add(mapRowToMap(rs, meta, columnCount));
            }
            return results;
        }

        BeanMeta rowMeta = getBeanMeta(elementType);
        PropertyMeta[] columnBindings = resolveColumnBindings(meta, columnCount, rowMeta);
        while (rs.next()) {
            results.add(mapRowToBean(rs, columnBindings, elementType));
        }
        return results;
    }

    private Map<String, Object> mapRowToMap(
            java.sql.ResultSet rs,
            ResultSetMetaData meta,
            int columnCount) throws SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int col = 1; col <= columnCount; col++) {
            String key = meta.getColumnLabel(col);
            if (key == null || key.isEmpty()) {
                key = meta.getColumnName(col);
            }
            row.put(key, rs.getObject(col));
        }
        return row;
    }

    private PropertyMeta[] resolveColumnBindings(
            ResultSetMetaData meta,
            int columnCount,
            BeanMeta rowMeta) throws SQLException {
        PropertyMeta[] bindings = new PropertyMeta[columnCount];
        for (int col = 1; col <= columnCount; col++) {
            String label = meta.getColumnLabel(col);
            String name = meta.getColumnName(col);
            bindings[col - 1] = rowMeta.findByColumn(label, name);
        }
        return bindings;
    }

    private Object mapRowToBean(
            java.sql.ResultSet rs,
            PropertyMeta[] columnBindings,
            Class<?> beanClass) throws SQLException {
        Object instance = instantiate(beanClass);
        for (int i = 0; i < columnBindings.length; i++) {
            PropertyMeta prop = columnBindings[i];
            if (prop == null) {
                continue;
            }
            Object rawValue = rs.getObject(i + 1);
            Object converted = convertValue(rawValue, prop.type, prop);
            if (converted != null || !prop.type.isPrimitive()) {
                prop.setValue(instance, converted);
            }
        }
        return instance;
    }

    private Object instantiate(Class<?> beanClass) {
        try {
            Constructor<?> ctor = beanClass.getDeclaredConstructor();
            ctor.setAccessible(true);
            return ctor.newInstance();
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException(
                    "Cannot instantiate result class [" + beanClass.getName() + "] via no-arg constructor", ex);
        }
    }

    private Object convertValue(Object raw, Class<?> targetType, PropertyMeta prop) throws SQLException {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Clob clob) {
            raw = clob.getSubString(1, (int) clob.length());
        } else if (raw instanceof Blob blob) {
            raw = blob.getBytes(1, (int) blob.length());
        }

        if (targetType == Object.class || targetType.isInstance(raw)) {
            return raw;
        }
        if (targetType == String.class) {
            return raw.toString();
        }

        Class<?> boxed = wrapPrimitive(targetType);
        if (boxed == Boolean.class) {
            if (raw instanceof Boolean b) {
                return b;
            }
            if (raw instanceof Number n) {
                return n.intValue() != 0;
            }
            String s = raw.toString().trim();
            return "1".equals(s) || "true".equalsIgnoreCase(s) || "Y".equalsIgnoreCase(s);
        }
        if (boxed == Integer.class) {
            return raw instanceof Number n ? n.intValue() : Integer.valueOf(raw.toString().trim());
        }
        if (boxed == Long.class) {
            return raw instanceof Number n ? n.longValue() : Long.valueOf(raw.toString().trim());
        }
        if (boxed == Short.class) {
            return raw instanceof Number n ? n.shortValue() : Short.valueOf(raw.toString().trim());
        }
        if (boxed == Byte.class) {
            return raw instanceof Number n ? n.byteValue() : Byte.valueOf(raw.toString().trim());
        }
        if (boxed == Double.class) {
            return raw instanceof Number n ? n.doubleValue() : Double.valueOf(raw.toString().trim());
        }
        if (boxed == Float.class) {
            return raw instanceof Number n ? n.floatValue() : Float.valueOf(raw.toString().trim());
        }
        if (boxed == Character.class) {
            String s = raw.toString();
            return s.isEmpty() ? null : s.charAt(0);
        }
        if (targetType == BigDecimal.class) {
            if (raw instanceof BigDecimal bd) {
                return bd;
            }
            if (raw instanceof BigInteger bi) {
                return new BigDecimal(bi);
            }
            if (raw instanceof Long || raw instanceof Integer || raw instanceof Short || raw instanceof Byte) {
                return BigDecimal.valueOf(((Number) raw).longValue());
            }
            return new BigDecimal(raw.toString().trim());
        }
        if (targetType == BigInteger.class) {
            if (raw instanceof BigDecimal bd) {
                return bd.toBigInteger();
            }
            if (raw instanceof Number n) {
                return BigInteger.valueOf(n.longValue());
            }
            return new BigInteger(raw.toString().trim());
        }
        if (targetType == LocalDate.class) {
            if (raw instanceof java.sql.Date sqlDate) {
                return sqlDate.toLocalDate();
            }
            if (raw instanceof Timestamp ts) {
                return ts.toLocalDateTime().toLocalDate();
            }
            if (raw instanceof Date d) {
                return d.toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
            }
            return LocalDate.parse(raw.toString().trim());
        }
        if (targetType == LocalTime.class) {
            if (raw instanceof Time sqlTime) {
                return sqlTime.toLocalTime();
            }
            if (raw instanceof Timestamp ts) {
                return ts.toLocalDateTime().toLocalTime();
            }
            return LocalTime.parse(raw.toString().trim());
        }
        if (targetType == LocalDateTime.class) {
            if (raw instanceof Timestamp ts) {
                return ts.toLocalDateTime();
            }
            if (raw instanceof java.sql.Date sqlDate) {
                return sqlDate.toLocalDate().atStartOfDay();
            }
            if (raw instanceof Date d) {
                return LocalDateTime.ofInstant(d.toInstant(), ZoneId.systemDefault());
            }
            return LocalDateTime.parse(raw.toString().trim());
        }
        if (targetType == Instant.class) {
            if (raw instanceof Timestamp ts) {
                return ts.toInstant();
            }
            if (raw instanceof Date d) {
                return d.toInstant();
            }
            return Instant.parse(raw.toString().trim());
        }
        if (targetType == OffsetDateTime.class) {
            if (raw instanceof Timestamp ts) {
                return ts.toInstant().atZone(ZoneId.systemDefault()).toOffsetDateTime();
            }
            if (raw instanceof Date d) {
                return d.toInstant().atZone(ZoneId.systemDefault()).toOffsetDateTime();
            }
            return OffsetDateTime.parse(raw.toString().trim());
        }
        if (targetType == java.sql.Date.class && raw instanceof Date d) {
            return new java.sql.Date(d.getTime());
        }
        if (targetType == Time.class && raw instanceof Date d) {
            return new Time(d.getTime());
        }
        if (targetType == Timestamp.class && raw instanceof Date d) {
            return new Timestamp(d.getTime());
        }
        if (targetType == Date.class && raw instanceof Date d) {
            return new Date(d.getTime());
        }
        if (targetType == UUID.class) {
            return UUID.fromString(raw.toString().trim());
        }
        if (targetType.isEnum()) {
            return convertEnum(raw, targetType, prop != null ? prop.enumType : EnumType.STRING);
        }

        return raw;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private Object convertEnum(Object raw, Class<?> enumClass, EnumType enumType) {
        Object[] constants = enumClass.getEnumConstants();
        if (enumType == EnumType.ORDINAL && raw instanceof Number n) {
            int ordinal = n.intValue();
            if (ordinal < 0 || ordinal >= constants.length) {
                throw new IllegalArgumentException(
                        "Invalid ordinal [" + ordinal + "] for enum " + enumClass.getName());
            }
            return constants[ordinal];
        }
        if (raw instanceof Number n) {
            int ordinal = n.intValue();
            if (ordinal >= 0 && ordinal < constants.length) {
                return constants[ordinal];
            }
        }
        return Enum.valueOf((Class<Enum>) enumClass, raw.toString().trim());
    }

    private int resolveSqlType(Class<?> javaType, PropertyMeta prop) {
        if (javaType == null) {
            return Types.OTHER;
        }
        Class<?> type = wrapPrimitive(javaType);
        if (type == String.class || type == Character.class || type == UUID.class) {
            return Types.VARCHAR;
        }
        if (type == Integer.class) {
            return Types.INTEGER;
        }
        if (type == Long.class) {
            return Types.BIGINT;
        }
        if (type == Short.class) {
            return Types.SMALLINT;
        }
        if (type == Byte.class) {
            return Types.TINYINT;
        }
        if (type == Float.class) {
            return Types.FLOAT;
        }
        if (type == Double.class) {
            return Types.DOUBLE;
        }
        if (type == BigDecimal.class || type == BigInteger.class) {
            return Types.DECIMAL;
        }
        if (type == Boolean.class) {
            return Types.BOOLEAN;
        }
        if (type == LocalDate.class || type == java.sql.Date.class) {
            return Types.DATE;
        }
        if (type == LocalTime.class || type == Time.class) {
            return Types.TIME;
        }
        if (type == LocalDateTime.class
                || type == Instant.class
                || type == OffsetDateTime.class
                || type == Timestamp.class
                || type == Date.class) {
            return Types.TIMESTAMP;
        }
        if (type == byte[].class) {
            return Types.VARBINARY;
        }
        if (type.isEnum()) {
            return (prop != null && prop.enumType == EnumType.ORDINAL) ? Types.INTEGER : Types.VARCHAR;
        }
        if (prop != null && prop.mode == ParamMode.RESULT_SET) {
            return Types.REF_CURSOR;
        }
        return Types.OTHER;
    }

    private boolean isSimpleType(Class<?> type) {
        Class<?> boxed = wrapPrimitive(type);
        return boxed == String.class
                || boxed == Boolean.class
                || boxed == Character.class
                || Number.class.isAssignableFrom(boxed)
                || Date.class.isAssignableFrom(boxed)
                || boxed == LocalDate.class
                || boxed == LocalTime.class
                || boxed == LocalDateTime.class
                || boxed == Instant.class
                || boxed == OffsetDateTime.class
                || boxed == byte[].class
                || boxed == UUID.class
                || boxed.isEnum();
    }

    private Class<?> wrapPrimitive(Class<?> type) {
        if (!type.isPrimitive()) {
            return type;
        }
        if (type == int.class) return Integer.class;
        if (type == long.class) return Long.class;
        if (type == double.class) return Double.class;
        if (type == float.class) return Float.class;
        if (type == boolean.class) return Boolean.class;
        if (type == short.class) return Short.class;
        if (type == byte.class) return Byte.class;
        if (type == char.class) return Character.class;
        return type;
    }

    private boolean resolveNeedsParameterForResultSet(EntityManager em) {
        try {
            SessionFactoryImplementor sfi = em.getEntityManagerFactory().unwrap(SessionFactoryImplementor.class);
            Dialect dialect = sfi.getJdbcServices().getDialect();
            if (dialect != null) {
                return dialect.getClass().getSimpleName().toLowerCase(Locale.ROOT).contains("oracle");
            }
        } catch (Exception ignored) {
            // Default to implicit ResultSet handling (SQL Server, DB2, MySQL, H2, etc.)
        }
        return false;
    }

    private void logInputParameters(List<BoundParam> sqlParams) {
        for (BoundParam param : sqlParams) {
            if (param.mode == ParamMode.IN || param.mode == ParamMode.IN_OUT) {
                log.debug("Procedure parameter [{} ({})]: {}", param.name, param.mode, param.value);
            }
        }
    }

    private BeanMeta getBeanMeta(Class<?> clazz) {
        return BEAN_META_CACHE.computeIfAbsent(clazz, JpaStoredProcedureExecutor::buildBeanMeta);
    }

    private static BeanMeta buildBeanMeta(Class<?> clazz) {
        List<Class<?>> hierarchy = new ArrayList<>();
        for (Class<?> current = clazz; current != null && current != Object.class; current = current.getSuperclass()) {
            hierarchy.add(current);
        }
        Collections.reverse(hierarchy);

        Map<String, PropertyMeta> byFieldName = new LinkedHashMap<>();
        for (Class<?> current : hierarchy) {
            for (Field field : current.getDeclaredFields()) {
                int modifiers = field.getModifiers();
                if (field.isSynthetic()
                        || Modifier.isStatic(modifiers)
                        || Modifier.isFinal(modifiers)
                        || Modifier.isTransient(modifiers)) {
                    continue;
                }
                Method getter = findGetter(clazz, field);
                Method setter = findSetter(clazz, field);
                if (isAnnotationPresent(field, getter, Transient.class)) {
                    continue;
                }
                field.setAccessible(true);
                ParamMode mode = resolveParamMode(field, getter);
                Column columnAnn = getAnnotation(field, getter, Column.class);
                String columnName = (columnAnn != null && !columnAnn.name().isBlank()) ? columnAnn.name() : null;
                Enumerated enumerated = getAnnotation(field, getter, Enumerated.class);
                EnumType enumType = enumerated != null ? enumerated.value() : EnumType.STRING;
                Class<?> elementType = resolveListElementType(field);

                PropertyMeta meta = new PropertyMeta(
                        field.getName(),
                        field.getType(),
                        elementType,
                        columnName,
                        enumType,
                        mode,
                        field,
                        getter,
                        setter);
                byFieldName.put(field.getName(), meta);
            }
        }

        return new BeanMeta(List.copyOf(byFieldName.values()));
    }

    private static ParamMode resolveParamMode(Field field, Method getter) {
        boolean isResultSet = isAnnotationPresent(field, getter, ResultSet.class);
        boolean isOut = isAnnotationPresent(field, getter, Out.class);
        boolean isInOut = isAnnotationPresent(field, getter, InOut.class);
        boolean isIn = isAnnotationPresent(field, getter, In.class);

        int count = (isResultSet ? 1 : 0) + (isOut ? 1 : 0) + (isInOut ? 1 : 0) + (isIn ? 1 : 0);
        if (count > 1) {
            throw new IllegalArgumentException(
                    "Field [" + field.getDeclaringClass().getName() + "#" + field.getName()
                            + "] cannot have multiple parameter direction annotations");
        }
        if (isResultSet) return ParamMode.RESULT_SET;
        if (isOut) return ParamMode.OUT;
        if (isInOut) return ParamMode.IN_OUT;
        return ParamMode.IN;
    }

    private static boolean isAnnotationPresent(Field field, Method getter, Class<? extends Annotation> annClass) {
        return getAnnotation(field, getter, annClass) != null;
    }

    private static <A extends Annotation> A getAnnotation(Field field, Method getter, Class<A> annClass) {
        A ann = field.getAnnotation(annClass);
        if (ann != null) {
            return ann;
        }
        return getter != null ? getter.getAnnotation(annClass) : null;
    }

    private static Method findGetter(Class<?> clazz, Field field) {
        String cap = capitalize(field.getName());
        String[] candidates = (field.getType() == boolean.class || field.getType() == Boolean.class)
                ? new String[]{"is" + cap, "get" + cap}
                : new String[]{"get" + cap};
        for (String candidate : candidates) {
            try {
                Method method = clazz.getMethod(candidate);
                if (method.getParameterCount() == 0 && method.getReturnType() != void.class) {
                    method.setAccessible(true);
                    return method;
                }
            } catch (NoSuchMethodException ignored) {
                // Fall back to direct field access
            }
        }
        return null;
    }

    private static Method findSetter(Class<?> clazz, Field field) {
        String name = "set" + capitalize(field.getName());
        try {
            Method method = clazz.getMethod(name, field.getType());
            method.setAccessible(true);
            return method;
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    private static String capitalize(String name) {
        if (name == null || name.isEmpty()) {
            return name;
        }
        return Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }

    private static Class<?> resolveListElementType(Field field) {
        if (!List.class.isAssignableFrom(field.getType())) {
            return null;
        }
        Type genericType = field.getGenericType();
        if (genericType instanceof ParameterizedType pt) {
            Type[] args = pt.getActualTypeArguments();
            if (args.length == 1) {
                Type arg = args[0];
                if (arg instanceof Class<?> c) {
                    return c;
                }
                if (arg instanceof ParameterizedType nestedPt && nestedPt.getRawType() instanceof Class<?> raw) {
                    return raw;
                }
            }
        }
        return null;
    }

    private static String snakeToCamel(String columnName) {
        if (columnName == null || columnName.isEmpty()) {
            return columnName;
        }
        StringBuilder sb = new StringBuilder(columnName.length());
        boolean upperNext = false;
        for (int i = 0; i < columnName.length(); i++) {
            char c = columnName.charAt(i);
            if (c == '_') {
                upperNext = true;
            } else if (upperNext) {
                sb.append(Character.toUpperCase(c));
                upperNext = false;
            } else {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString();
    }

    private enum ParamMode {
        IN,
        OUT,
        IN_OUT,
        RESULT_SET
    }

    private static final class BoundParam {
        final PropertyMeta property;
        final String name;
        final Object value;
        final Class<?> type;
        final ParamMode mode;

        BoundParam(PropertyMeta property, String name, Object value, Class<?> type, ParamMode mode) {
            this.property = property;
            this.name = name;
            this.value = value;
            this.type = type;
            this.mode = mode;
        }
    }

    private static final class BeanMeta {
        final List<PropertyMeta> properties;
        final Map<String, PropertyMeta> byColumnUpper = new HashMap<>();
        final Map<String, PropertyMeta> byPropertyLower = new HashMap<>();

        BeanMeta(List<PropertyMeta> properties) {
            this.properties = properties;
            for (PropertyMeta prop : properties) {
                if (prop.columnName != null) {
                    byColumnUpper.putIfAbsent(prop.columnName.toUpperCase(Locale.ROOT), prop);
                }
                byPropertyLower.putIfAbsent(prop.name.toLowerCase(Locale.ROOT), prop);
            }
        }

        PropertyMeta findByColumn(String columnLabel, String columnName) {
            if (columnLabel != null && !columnLabel.isEmpty()) {
                PropertyMeta byAnn = byColumnUpper.get(columnLabel.toUpperCase(Locale.ROOT));
                if (byAnn != null) return byAnn;
            }
            if (columnName != null && !columnName.isEmpty()) {
                PropertyMeta byAnn = byColumnUpper.get(columnName.toUpperCase(Locale.ROOT));
                if (byAnn != null) return byAnn;
            }
            if (columnLabel != null && !columnLabel.isEmpty()) {
                PropertyMeta byProp = byPropertyLower.get(snakeToCamel(columnLabel).toLowerCase(Locale.ROOT));
                if (byProp != null) return byProp;
                byProp = byPropertyLower.get(columnLabel.toLowerCase(Locale.ROOT));
                if (byProp != null) return byProp;
            }
            if (columnName != null && !columnName.isEmpty()) {
                PropertyMeta byProp = byPropertyLower.get(snakeToCamel(columnName).toLowerCase(Locale.ROOT));
                if (byProp != null) return byProp;
                byProp = byPropertyLower.get(columnName.toLowerCase(Locale.ROOT));
                if (byProp != null) return byProp;
            }
            return null;
        }
    }

    private static final class PropertyMeta {
        final String name;
        final Class<?> type;
        final Class<?> listElementType;
        final String columnName;
        final EnumType enumType;
        final ParamMode mode;
        final Field field;
        final Method getter;
        final Method setter;

        PropertyMeta(
                String name,
                Class<?> type,
                Class<?> listElementType,
                String columnName,
                EnumType enumType,
                ParamMode mode,
                Field field,
                Method getter,
                Method setter) {
            this.name = name;
            this.type = type;
            this.listElementType = listElementType;
            this.columnName = columnName;
            this.enumType = enumType;
            this.mode = mode;
            this.field = field;
            this.getter = getter;
            this.setter = setter;
        }

        Object getValue(Object target) {
            try {
                return getter != null ? getter.invoke(target) : field.get(target);
            } catch (ReflectiveOperationException ex) {
                throw new IllegalStateException(
                        "Failed to read property [" + name + "] on " + target.getClass().getName(), ex);
            }
        }

        void setValue(Object target, Object value) {
            try {
                if (setter != null) {
                    setter.invoke(target, value);
                } else {
                    field.set(target, value);
                }
            } catch (ReflectiveOperationException ex) {
                throw new IllegalStateException(
                        "Failed to write property [" + name + "] on " + target.getClass().getName(), ex);
            }
        }
    }
}
