package vn.com.group.insurance.common.support;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.hibernate.dialect.Dialect;
import org.hibernate.engine.jdbc.spi.JdbcServices;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import vn.com.group.insurance.common.annotation.In;
import vn.com.group.insurance.common.annotation.InOut;
import vn.com.group.insurance.common.annotation.Out;
import vn.com.group.insurance.common.annotation.ResultSet;
import vn.com.group.insurance.common.repository.DbRepository;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest(classes = JpaStoredProcedureExecutorTest.TestConfig.class)
class JpaStoredProcedureExecutorTest {

    @Autowired
    private TestItemRepository testItemRepository;

    @PersistenceContext
    private EntityManager entityManager;

    @Autowired
    private DataSource dataSource;

    private static volatile int noParamCallCount = 0;

    @BeforeEach
    void setUpDatabase() throws SQLException {
        noParamCallCount = 0;
        try (Connection conn = dataSource.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute("DELETE FROM T_TEST_ITEM");
            stmt.execute("DROP ALIAS IF EXISTS SP_NO_PARAM");
            stmt.execute("DROP ALIAS IF EXISTS SP_FIND_ITEMS_BY_STATUS");
            stmt.execute("CREATE ALIAS SP_NO_PARAM FOR \""
                    + H2Procedures.class.getName() + ".spNoParam\"");
            stmt.execute("CREATE ALIAS SP_FIND_ITEMS_BY_STATUS FOR \""
                    + H2Procedures.class.getName() + ".spFindItemsByStatus\"");
        }
    }

    // --- H2 Stored Procedure Implementations ---

    public static class H2Procedures {
        public static void spNoParam() {
            noParamCallCount++;
        }

        public static java.sql.ResultSet spFindItemsByStatus(Connection conn, String status) throws SQLException {
            String sql = status == null
                    ? "SELECT ID, ITEM_CODE, ITEM_NAME, AMOUNT, EFFECTIVE_DATE, STATUS FROM T_TEST_ITEM ORDER BY ID"
                    : "SELECT ID, ITEM_CODE, ITEM_NAME, AMOUNT, EFFECTIVE_DATE, STATUS FROM T_TEST_ITEM WHERE STATUS = ? ORDER BY ID";
            PreparedStatement ps = conn.prepareStatement(sql);
            if (status != null) {
                ps.setString(1, status);
            }
            return ps.executeQuery();
        }
    }

    // --- Real JPA + H2 Integration Tests via DbRepository.call(...) ---

    @Test
    @DisplayName("DbRepository.call(procedureName) invokes zero-argument stored procedure")
    void testCallNoParametersViaDbRepository() {
        testItemRepository.call("SP_NO_PARAM");
        assertThat(noParamCallCount).isEqualTo(1);
    }

    @Test
    @Transactional
    @DisplayName("DbRepository.call(procedureName, param) flushes JPA entities and maps @ResultSet List<Dto>")
    void testCallWithInAndResultSetListInTransaction() {
        TestItemEntity e1 = new TestItemEntity("ITM-01", "Group Life", new BigDecimal("1500.50"), LocalDate.of(2026, 1, 10), ItemStatus.ACTIVE);
        TestItemEntity e2 = new TestItemEntity("ITM-02", "Health Care", new BigDecimal("2500.00"), LocalDate.of(2026, 2, 20), ItemStatus.INACTIVE);
        TestItemEntity e3 = new TestItemEntity("ITM-03", "Accident Shield", new BigDecimal("800.25"), LocalDate.of(2026, 3, 5), ItemStatus.ACTIVE);
        testItemRepository.save(e1);
        testItemRepository.save(e2);
        testItemRepository.save(e3);

        FindItemsParam param = new FindItemsParam();
        param.setStatus("ACTIVE");

        testItemRepository.call("SP_FIND_ITEMS_BY_STATUS", param);

        assertThat(param.getItems()).hasSize(2);
        assertThat(param.getItems().get(0).getCode()).isEqualTo("ITM-01");
        assertThat(param.getItems().get(0).getItemName()).isEqualTo("Group Life");
        assertThat(param.getItems().get(0).getAmount()).isEqualByComparingTo("1500.50");
        assertThat(param.getItems().get(0).getEffectiveDate()).isEqualTo(LocalDate.of(2026, 1, 10));
        assertThat(param.getItems().get(0).getStatus()).isEqualTo(ItemStatus.ACTIVE);
        assertThat(param.getItems().get(1).getCode()).isEqualTo("ITM-03");
    }

    @Test
    @DisplayName("DbRepository.call supports null @In parameter and works outside @Transactional")
    void testCallOutsideTransactionWithNullInParameter() throws SQLException {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "INSERT INTO T_TEST_ITEM (ITEM_CODE, ITEM_NAME, AMOUNT, EFFECTIVE_DATE, STATUS) VALUES (?, ?, ?, ?, ?)")) {
            ps.setString(1, "ITM-10");
            ps.setString(2, "Travel Care");
            ps.setBigDecimal(3, new BigDecimal("99.99"));
            ps.setDate(4, java.sql.Date.valueOf(LocalDate.of(2026, 4, 1)));
            ps.setString(5, "ACTIVE");
            ps.executeUpdate();
        }

        FindItemsMapParam param = new FindItemsMapParam();
        param.status = null; // explicitly null

        testItemRepository.call("SP_FIND_ITEMS_BY_STATUS", param);

        assertThat(param.rows).hasSize(1);
        assertThat(param.rows.get(0)).containsEntry("ITEM_CODE", "ITM-10");
        assertThat(param.rows.get(0)).containsEntry("ITEM_NAME", "Travel Care");
    }

    // --- Unit Tests for @Out, @InOut, Multiple @ResultSet, Mixed UpdateCount, and Oracle REF_CURSOR ---

    @Test
    @DisplayName("Supports @In, @Out, @InOut, @Transient, Map params, and multiple @ResultSet outputs")
    void testOutInOutAndMultipleResultSets() throws SQLException {
        CallableStatement stmt = mock(CallableStatement.class);
        Connection conn = mock(Connection.class);
        when(conn.prepareCall("{call SP_PROCESS_POLICY(?, ?, ?, ?)}")).thenReturn(stmt);

        // First result is an update count (false, updateCount=1), then ResultSet 1, then ResultSet 2
        java.sql.ResultSet rs1 = mockResultSet(
                new String[]{"ITEM_CODE", "ITEM_NAME"},
                new Object[][]{{"POL-1", "Policy One"}});
        java.sql.ResultSet rs2 = mockResultSet(
                new String[]{"TOTAL_COUNT"},
                new Object[][]{{42L}});

        when(stmt.execute()).thenReturn(false);
        when(stmt.getUpdateCount()).thenReturn(1, -1);
        when(stmt.getMoreResults()).thenReturn(true, true, false);
        when(stmt.getResultSet()).thenReturn(rs1, rs2);

        when(stmt.getObject(3)).thenReturn(new BigDecimal("1234.56"));
        when(stmt.getObject(4)).thenReturn("UPDATED_TOKEN");

        JpaStoredProcedureExecutor executor = createExecutorWithMockConnection(conn, false);

        ComplexProcParam param = new ComplexProcParam();
        param.customerCode = "CUST-99";
        param.nullableNote = null;
        param.token = "INIT_TOKEN";
        param.ignoredTransient = "SHOULD_NOT_BE_BOUND";

        executor.call("SP_PROCESS_POLICY", param);

        InOrder order = inOrder(stmt);
        order.verify(stmt).setObject(1, "CUST-99");
        order.verify(stmt).setNull(2, Types.VARCHAR);
        order.verify(stmt).registerOutParameter(3, Types.DECIMAL);
        order.verify(stmt).setObject(4, "INIT_TOKEN");
        order.verify(stmt).registerOutParameter(4, Types.VARCHAR);
        order.verify(stmt).execute();

        assertThat(param.totalPremium).isEqualByComparingTo("1234.56");
        assertThat(param.token).isEqualTo("UPDATED_TOKEN");
        assertThat(param.policies).hasSize(1);
        assertThat(param.policies.get(0).getCode()).isEqualTo("POL-1");
        assertThat(param.totalCount).isEqualTo(42L);
    }

    @Test
    @DisplayName("Registers REF_CURSOR parameter when dialect is Oracle")
    void testOracleRefCursorBehavior() throws SQLException {
        CallableStatement stmt = mock(CallableStatement.class);
        Connection conn = mock(Connection.class);
        when(conn.prepareCall("{call SP_ORACLE_ITEMS(?, ?)}")).thenReturn(stmt);

        java.sql.ResultSet cursorRs = mockResultSet(
                new String[]{"ITEM_CODE", "ITEM_NAME"},
                new Object[][]{{"ORA-1", "Oracle Policy"}});
        when(stmt.execute()).thenReturn(false);
        when(stmt.getObject(2)).thenReturn(cursorRs);

        JpaStoredProcedureExecutor executor = createExecutorWithMockConnection(conn, true);

        FindItemsParam param = new FindItemsParam();
        param.setStatus("ACTIVE");
        executor.call("SP_ORACLE_ITEMS", param);

        verify(stmt).setObject(1, "ACTIVE");
        verify(stmt).registerOutParameter(2, Types.REF_CURSOR);
        verify(cursorRs).close();
        assertThat(param.getItems()).hasSize(1);
        assertThat(param.getItems().get(0).getCode()).isEqualTo("ORA-1");
    }

    @Test
    @DisplayName("Supports Map<String, Object> as IN parameter container and rejects invalid inputs")
    void testMapParameterAndValidation() throws SQLException {
        CallableStatement stmt = mock(CallableStatement.class);
        Connection conn = mock(Connection.class);
        when(conn.prepareCall("{call SP_MAP_PROC(?, ?)}")).thenReturn(stmt);
        when(stmt.execute()).thenReturn(false);

        JpaStoredProcedureExecutor executor = createExecutorWithMockConnection(conn, false);

        Map<String, Object> mapParam = new LinkedHashMap<>();
        mapParam.put("p1", "ABC");
        mapParam.put("p2", 100);
        executor.call("SP_MAP_PROC", mapParam);

        verify(stmt).setObject(1, "ABC");
        verify(stmt).setObject(2, 100);

        assertThatThrownBy(() -> executor.call("  "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> executor.call("SP_INVALID", new ConflictingAnnotationsParam()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // --- Helpers ---

    private JpaStoredProcedureExecutor createExecutorWithMockConnection(Connection conn, boolean oracleDialect) {
        EntityManager em = mock(EntityManager.class);
        SessionFactoryImplementor emf = mock(SessionFactoryImplementor.class);
        JdbcServices jdbcServices = mock(JdbcServices.class);
        Dialect dialect = oracleDialect ? new FakeOracleDialect() : new FakeStandardDialect();

        when(em.getEntityManagerFactory()).thenReturn(emf);
        when(emf.unwrap(SessionFactoryImplementor.class)).thenReturn(emf);
        when(emf.getJdbcServices()).thenReturn(jdbcServices);
        when(jdbcServices.getDialect()).thenReturn(dialect);

        Session session = mock(Session.class);
        when(em.isJoinedToTransaction()).thenReturn(true);
        when(em.unwrap(Session.class)).thenReturn(session);
        doAnswer(invocation -> {
            org.hibernate.jdbc.Work work = invocation.getArgument(0);
            work.execute(conn);
            return null;
        }).when(session).doWork(org.mockito.ArgumentMatchers.any());

        return new JpaStoredProcedureExecutor(em);
    }

    private java.sql.ResultSet mockResultSet(String[] columns, Object[][] rows) throws SQLException {
        java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
        ResultSetMetaData meta = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(columns.length);
        for (int i = 0; i < columns.length; i++) {
            when(meta.getColumnLabel(i + 1)).thenReturn(columns[i]);
            when(meta.getColumnName(i + 1)).thenReturn(columns[i]);
        }

        final int[] cursor = {-1};
        when(rs.next()).thenAnswer(inv -> {
            cursor[0]++;
            return cursor[0] < rows.length;
        });
        for (int c = 0; c < columns.length; c++) {
            final int colIdx = c;
            when(rs.getObject(colIdx + 1)).thenAnswer(inv -> rows[cursor[0]][colIdx]);
        }
        return rs;
    }

    private static class FakeOracleDialect extends org.hibernate.dialect.OracleDialect {
    }

    private static class FakeStandardDialect extends org.hibernate.dialect.H2Dialect {
    }

    // --- Test Parameter & DTO Classes ---

    public enum ItemStatus {
        ACTIVE, INACTIVE
    }

    public static class ItemRowDto {
        @Column(name = "ITEM_CODE")
        private String code;
        private String itemName;
        private BigDecimal amount;
        private LocalDate effectiveDate;
        @Enumerated(EnumType.STRING)
        private ItemStatus status;

        public String getCode() {
            return code;
        }

        public String getItemName() {
            return itemName;
        }

        public BigDecimal getAmount() {
            return amount;
        }

        public LocalDate getEffectiveDate() {
            return effectiveDate;
        }

        public ItemStatus getStatus() {
            return status;
        }
    }

    public static class FindItemsParam {
        @In
        private String status;

        @ResultSet
        private List<ItemRowDto> items;

        public String getStatus() {
            return status;
        }

        public void setStatus(String status) {
            this.status = status;
        }

        public List<ItemRowDto> getItems() {
            return items;
        }

        public void setItems(List<ItemRowDto> items) {
            this.items = items;
        }
    }

    public static class FindItemsMapParam {
        public String status;

        @ResultSet
        public List<Map<String, Object>> rows;
    }

    public static class ComplexProcParam {
        public String customerCode; // unannotated -> defaults to @In

        @In
        public String nullableNote;

        @Out
        public BigDecimal totalPremium;

        @InOut
        public String token;

        @Transient
        public String ignoredTransient;

        @ResultSet
        public List<ItemRowDto> policies;

        @ResultSet
        public Long totalCount;
    }

    public static class ConflictingAnnotationsParam {
        @In
        @Out
        public String bad;
    }

    // --- Minimal Test Entity, Repository & Spring Config ---

    @Entity
    @Table(name = "T_TEST_ITEM")
    public static class TestItemEntity {
        @Id
        @GeneratedValue(strategy = GenerationType.IDENTITY)
        @Column(name = "ID")
        private Long id;

        @Column(name = "ITEM_CODE", nullable = false)
        private String itemCode;

        @Column(name = "ITEM_NAME", nullable = false)
        private String itemName;

        @Column(name = "AMOUNT", precision = 18, scale = 2)
        private BigDecimal amount;

        @Column(name = "EFFECTIVE_DATE")
        private LocalDate effectiveDate;

        @Enumerated(EnumType.STRING)
        @Column(name = "STATUS", nullable = false)
        private ItemStatus status;

        public TestItemEntity() {
        }

        public TestItemEntity(String itemCode, String itemName, BigDecimal amount, LocalDate effectiveDate, ItemStatus status) {
            this.itemCode = itemCode;
            this.itemName = itemName;
            this.amount = amount;
            this.effectiveDate = effectiveDate;
            this.status = status;
        }
    }

    @Repository
    public interface TestItemRepository extends DbRepository<TestItemEntity, Long> {
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @EnableJpaRepositories(
            basePackageClasses = TestItemRepository.class,
            considerNestedRepositories = true,
            repositoryFactoryBeanClass = DbRepositoryFactoryBean.class
    )
    static class TestConfig {

        @Bean
        DataSource dataSource() {
            return DataSourceBuilder.create()
                    .url("jdbc:h2:mem:sp_test_db;DB_CLOSE_DELAY=-1")
                    .username("sa")
                    .password("")
                    .driverClassName("org.h2.Driver")
                    .build();
        }

        @Bean
        LocalContainerEntityManagerFactoryBean entityManagerFactory(DataSource dataSource) {
            LocalContainerEntityManagerFactoryBean emf = new LocalContainerEntityManagerFactoryBean();
            emf.setDataSource(dataSource);
            emf.setPackagesToScan(TestItemEntity.class.getPackageName());
            emf.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            Properties props = new Properties();
            props.setProperty("hibernate.hbm2ddl.auto", "create-drop");
            props.setProperty("hibernate.dialect", "org.hibernate.dialect.H2Dialect");
            emf.setJpaProperties(props);
            return emf;
        }

        @Bean
        PlatformTransactionManager transactionManager(LocalContainerEntityManagerFactoryBean entityManagerFactory) {
            return new JpaTransactionManager(entityManagerFactory.getObject());
        }
    }
}
