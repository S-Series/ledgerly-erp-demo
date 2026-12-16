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
 *
 * <p>A transaction that starts without a scope sends nothing: there is nothing to undo, because
 * the previous transaction's settings ended with it. That saves a round trip on transactions
 * that are not about tenant data (session storage, the first step of login).
 */
public class TenantTransactionManager extends JdbcTransactionManager {
	/** Takes the tenant id and the user id as text; empty text means "none". */
	public static final String BIND_SCOPE_SQL =
			"SELECT set_config('app.tenant_id', ?, true), set_config('app.user_id', ?, true)";

	public TenantTransactionManager(DataSource dataSource) {
		super(dataSource);
	}

	@Override
	protected void doBegin(Object transaction, TransactionDefinition definition) {
		super.doBegin(transaction, definition);
		TenantContext.Scope scope = TenantContext.current();
		if (scope == null || (scope.tenantId() == null && scope.userId() == null)) {
			return;
		}
		String tenantId = scope.tenantId() == null ? "" : scope.tenantId().toString();
		String userId = scope.userId() == null ? "" : scope.userId().toString();
		Connection connection = DataSourceUtils.getConnection(obtainDataSource());
		try (PreparedStatement statement = connection.prepareStatement(BIND_SCOPE_SQL)) {
			statement.setString(1, tenantId);
			statement.setString(2, userId);
			statement.execute();
		} catch (SQLException e) {
			doCleanupAfterCompletion(transaction);
			throw new CannotCreateTransactionException("Could not bind tenant scope to transaction", e);
		}
	}
}
