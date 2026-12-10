package com.example.stadium.config;

import java.util.LinkedHashMap;
import java.util.Map;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.boot.jpa.EntityManagerFactoryBuilder;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/**
 * Secondary PostgreSQL JPA configuration.
 *
 * baseball.datasource 계열을 사용하며, 현재 범위는 stadium 도메인 전용이다.
 * KBO/Prediction까지 PostgreSQL로 확장하려면 repository 스캔 범위 변경만으로
 * 끝나지 않고 서비스 계층의 transactionManager 경계 재설계가 함께 필요하다.
 */
@Configuration
@EnableTransactionManagement
@EnableJpaRepositories(
		basePackages = "com.example.stadium.repository",
		entityManagerFactoryRef = "stadiumEntityManagerFactory",
		transactionManagerRef = "stadiumTransactionManager"
)
public class StadiumPostgresJpaConfig {

	/**
	 * 야구 데이터소스(stadiumDataSource) 풀 이름. 홈 화면, 예측, 다이어리, 정산이 모두 이 풀을 공유한다.
	 * Prometheus 의 {@code pool} 라벨과 로그에 그대로 노출된다.
	 * 지정하지 않으면 생성 순서대로 HikariPool-1, -2 가 붙어 어느 DB 의 풀인지 알 수 없다.
	 */
	public static final String BASEBALL_POOL_NAME = "baseball";

	private static final String HIBERNATE_DEFAULT_SCHEMA = "hibernate.default_schema";
	private static final String HIBERNATE_HBM2DDL_AUTO = "hibernate.hbm2ddl.auto";
	private static final String HIBERNATE_DIALECT = "hibernate.dialect";
	private static final String HIBERNATE_ALLOW_METADATA = "hibernate.boot.allow_jdbc_metadata_access";
	private static final String HIBERNATE_METADATA_DEFAULTS = "hibernate.temp.use_jdbc_metadata_defaults";

	@Value("${baseball.datasource.data-source-properties.currentSchema:public}")
	private String stadiumDefaultSchema;

	@Value("${baseball.jpa.hibernate.ddl-auto:none}")
	private String stadiumDdlAuto;

	// 야구 데이터소스가 Oracle(ADB)로 옮겨갈 수 있어 방언을 파라미터화한다.
	// 기본값은 PostgreSQL 이므로 이 값을 지정하지 않으면 동작이 바뀌지 않는다.
	// 반드시 baseball.datasource.driver-class-name 과 함께 바꿔야 한다 —
	// 한쪽만 바꾸면 기동은 되지만 첫 쿼리에서 깨진다.
	@Value("${baseball.jpa.database-platform:org.hibernate.dialect.PostgreSQLDialect}")
	private String stadiumDialect;

	@Bean
	@ConfigurationProperties("baseball.datasource")
	public DataSourceProperties stadiumDataSourceProperties() {
		return new DataSourceProperties();
	}

	@Bean
	@ConfigurationProperties("baseball.datasource.data-source-properties")
	public Map<String, String> stadiumDataSourceJdbcProperties() {
		return new LinkedHashMap<>();
	}

	@Bean
	@ConfigurationProperties("baseball.datasource.hikari")
	public HikariConfig stadiumHikariConfig(
			@Qualifier("stadiumDataSourceProperties") DataSourceProperties stadiumProperties,
			@Qualifier("stadiumDataSourceJdbcProperties") Map<String, String> jdbcProperties) {
		HikariConfig config = new HikariConfig();
		config.setPoolName(BASEBALL_POOL_NAME);
		config.setJdbcUrl(stadiumProperties.getUrl());
		config.setUsername(stadiumProperties.getUsername());
		config.setPassword(stadiumProperties.getPassword());
		if (stadiumProperties.getDriverClassName() != null && !stadiumProperties.getDriverClassName().isBlank()) {
			config.setDriverClassName(stadiumProperties.getDriverClassName());
		}
		for (Map.Entry<String, String> entry : jdbcProperties.entrySet()) {
			config.addDataSourceProperty(entry.getKey(), entry.getValue());
		}
		// 아래 값은 "yml 에 해당 키가 없을 때의 폴백"이다. 이 빈은 @ConfigurationProperties 로 바인딩되어
		// baseball.datasource.hikari.* 가 있으면 그 값이 이 값을 덮어쓴다. 운영(prod)은 application.yml 의
		// 값(minimum-idle 5, connection-timeout 30000 등)이 적용되므로 여기 값은 쓰이지 않는다.
		// 다만 src/test/resources/application.yml 에는 hikari 블록이 없어서 테스트에서는 이 값이 실제로
		// 적용된다. 그러니 "죽은 코드"로 보고 지우면 테스트의 풀 동작이 바뀐다.
		// 반면 initializationFailTimeout(-1)은 yml 에 없는 키라 모든 환경에서 이 값이 쓰인다
		// (기동 시 야구 DB 에 연결하지 못해도 앱이 뜨도록).
		config.setMinimumIdle(0);
		config.setInitializationFailTimeout(-1);
		config.setConnectionTimeout(3000);
		config.setValidationTimeout(2000);
		config.setKeepaliveTime(45000);
		return config;
	}

	@Bean
	public HikariDataSource stadiumDataSource(
			@Qualifier("stadiumHikariConfig") HikariConfig stadiumHikariConfig) {
		return new HikariDataSource(stadiumHikariConfig);
	}

	@Bean
	public LocalContainerEntityManagerFactoryBean stadiumEntityManagerFactory(
			EntityManagerFactoryBuilder builder,
			@Qualifier("stadiumDataSource") DataSource stadiumDataSource) {
		Map<String, Object> jpaProperties = new LinkedHashMap<>();
		jpaProperties.put(HIBERNATE_DEFAULT_SCHEMA, stadiumDefaultSchema);
		jpaProperties.put(HIBERNATE_HBM2DDL_AUTO, stadiumDdlAuto);
		// Metadata access is disabled, so keep an explicit dialect for stable test/CI boot.
		jpaProperties.put(HIBERNATE_DIALECT, stadiumDialect);
		jpaProperties.put(HIBERNATE_ALLOW_METADATA, false);
		jpaProperties.put(HIBERNATE_METADATA_DEFAULTS, false);

		return builder
				.dataSource(stadiumDataSource)
				.packages("com.example.stadium.entity")
				.persistenceUnit("stadium")
				.properties(jpaProperties)
				.build();
	}

	@Bean
	public PlatformTransactionManager stadiumTransactionManager(
			LocalContainerEntityManagerFactoryBean stadiumEntityManagerFactory) {
		return new JpaTransactionManager(stadiumEntityManagerFactory.getObject());
	}
}
