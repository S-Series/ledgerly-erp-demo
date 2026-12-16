package ledgerly.platform;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionDefinition;

/**
 * Binds the tenant scope to each transaction with transaction-local settings.
 *
 * <p>The settings end with the transaction, so a pooled connection can never carry one tenant's
 * scope into another request. Work done outside a transaction has no scope and sees no rows.
 */
public class TenantTransactionManager extends JdbcTransactionManager {

	public TenantTransactionManager(DataSource dataSource) {
		super(dataSource);
	}

	@Override
	protected void doBegin(Object transaction, TransactionDefinition definition) {
		super.doBegin(transaction, definition);
		TenantContext.Scope scope = TenantContext.current();
		String tenantId = scope == null || scope.tenantId() == null ? "" : scope.tenantId().toString();
		String userId = scope == null || scope.userId() == null ? "" : scope.userId().toString();
		Connection connection = DataSourceUtils.getConnection(obtainDataSource());
		try (PreparedStatement statement = connection.prepareStatement(
				"SELECT set_config('app.tenant_id', ?, true), set_config('app.user_id', ?, true)")) {
			statement.setString(1, tenantId);
			statement.setString(2, userId);
			statement.execute();
		} catch (SQLException e) {
			doCleanupAfterCompletion(transaction);
			throw new CannotCreateTransactionException("Could not bind tenant scope to transaction", e);
		}
	}
}
