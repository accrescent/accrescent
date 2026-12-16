// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.adapters.driven.datastore2.vertx

import app.accrescent.server.core.Error
import app.accrescent.server.core.causedBy
import app.accrescent.server.domain.ports.driven.datastore2.DataStoreError
import arrow.core.None
import arrow.core.Option
import arrow.core.firstOrNone
import arrow.core.raise.Raise
import arrow.core.raise.catch
import io.vertx.kotlin.coroutines.coAwait
import io.vertx.sqlclient.Row
import io.vertx.sqlclient.SqlConnection
import io.vertx.sqlclient.Tuple

/**
 * Executes a query which may return any number of rows.
 *
 * @param sql the SQL query to execute.
 * @param params the query's parameters.
 * @param mapError converter from exceptions thrown during execution to [DataStoreError].
 * @return the rows returned by the query.
 */
context(raise: Raise<DataStoreError>)
suspend fun SqlConnection.executeQuery(
    sql: String,
    params: Tuple,
    mapError: (Throwable) -> DataStoreError,
): List<Row> {
    val rows = catch({ preparedQuery(sql).execute(params).coAwait() }) {
        raise.raise(mapError(it))
    }

    return rows.toList()
}

/**
 * Executes a query which should return at most one row.
 *
 * Raises [DataStoreError.IllegalState] if any number of rows are returned other than zero or one.
 *
 * @param sql the SQL query to execute.
 * @param params the query's parameters.
 * @param mapError converter from exceptions thrown during execution to [DataStoreError].
 * @return the row returned by the query, or [None] if it returned no rows.
 */
context(raise: Raise<DataStoreError>)
suspend fun SqlConnection.executeOptionalQuery(
    sql: String,
    params: Tuple,
    mapError: (Throwable) -> DataStoreError,
): Option<Row> {
    val rows = catch({ preparedQuery(sql).execute(params).coAwait() }) {
        raise.raise(mapError(it))
    }
    if (rows.size() != 0 && rows.size() != 1) {
        raise.raise(
            DataStoreError.IllegalState().causedBy(UnexpectedResultSize("0 or 1", rows.size()))
        )
    }

    return rows.firstOrNone()
}

/**
 * Executes a query which should return exactly one row.
 *
 * Raises [DataStoreError.IllegalState] if the query returns any other number of rows.
 *
 * @param sql the SQL query to execute.
 * @param params the query's parameters.
 * @param mapError converter from exceptions thrown during execution to [DataStoreError].
 * @return the row returned by the query.
 */
context(raise: Raise<DataStoreError>)
suspend fun SqlConnection.executeSingleQuery(
    sql: String,
    params: Tuple,
    mapError: (Throwable) -> DataStoreError,
): Row {
    val rows = catch({ preparedQuery(sql).execute(params).coAwait() }) {
        raise.raise(mapError(it))
    }
    if (rows.size() != 1) {
        raise.raise(DataStoreError.IllegalState().causedBy(UnexpectedResultSize("1", rows.size())))
    }

    return rows.first()
}

/**
 * Executes a statement which may affect any number of rows.
 *
 * @param sql the SQL statement to execute.
 * @param params the statement's parameters.
 * @param mapError converter from exceptions thrown during execution to [DataStoreError].
 * @return the number of rows the statement affected.
 */
context(raise: Raise<DataStoreError>)
suspend fun SqlConnection.executeUpdate(
    sql: String,
    params: Tuple,
    mapError: (Throwable) -> DataStoreError,
): Int {
    val rows = catch({ preparedQuery(sql).execute(params).coAwait() }) {
        raise.raise(mapError(it))
    }

    return rows.rowCount()
}

/**
 * Executes a query which should affect at most one row.
 *
 * Raises [DataStoreError.IllegalState] if any number of rows are affected other than zero or one.
 *
 * @param sql the SQL statement to execute.
 * @param params the statement's parameters.
 * @param mapError converter from exceptions thrown during execution to [DataStoreError].
 * @return whether the statement affected a row.
 */
context(raise: Raise<DataStoreError>)
suspend fun SqlConnection.executeOptionalUpdate(
    sql: String,
    params: Tuple,
    mapError: (Throwable) -> DataStoreError,
): Boolean {
    val rows = catch({ preparedQuery(sql).execute(params).coAwait() }) {
        raise.raise(mapError(it))
    }
    if (rows.rowCount() != 0 && rows.rowCount() != 1) {
        raise.raise(
            DataStoreError.IllegalState().causedBy(UnexpectedRowCount("0 or 1", rows.rowCount()))
        )
    }

    return rows.rowCount() == 1
}

/**
 * Executes a query which should affect exactly one row.
 *
 * Raises [DataStoreError.EntityNotFound] if the statement affects no rows or
 * [DataStoreError.IllegalState] if it affects more than one row.
 *
 * @param sql the SQL statement to execute.
 * @param params the statement's parameters.
 * @param mapError converter from exceptions thrown during execution to [DataStoreError].
 */
context(raise: Raise<DataStoreError>)
suspend fun SqlConnection.executeSingleUpdate(
    sql: String,
    params: Tuple,
    mapError: (Throwable) -> DataStoreError,
) {
    val rows = catch({ preparedQuery(sql).execute(params).coAwait() }) {
        raise.raise(mapError(it))
    }
    when (rows.rowCount()) {
        0 -> raise.raise(
            DataStoreError.EntityNotFound().causedBy(UnexpectedRowCount("1", rows.rowCount()))
        )

        1 -> Unit
        else -> raise.raise(
            DataStoreError.IllegalState().causedBy(UnexpectedRowCount("1", rows.rowCount()))
        )
    }
}

/**
 * A statement affected a different number of rows than expected.
 *
 * @param expected a description of the number of rows the statement was expected to affect.
 * @param actual the number of rows the statement actually affected.
 */
private class UnexpectedRowCount(expected: String, actual: Int) : Error() {
    override val message = "expected statement to affect $expected rows, but it affected $actual"
}

/**
 * A query reported returning a different number of rows than expected.
 *
 * @param expected a description of the number of rows the query was expected to return.
 * @param actual the number of rows the query reported returning.
 */
private class UnexpectedResultSize(expected: String, actual: Int) : Error() {
    override val message = "expected query to return $expected rows, but it returned $actual"
}
