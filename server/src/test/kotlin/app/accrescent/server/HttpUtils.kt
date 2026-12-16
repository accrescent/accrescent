// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server

import app.accrescent.server.core.Bytes
import app.accrescent.server.domain.uri.HttpUri
import kotlinx.coroutines.future.await
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

/**
 * The range of HTTP client error status codes.
 */
val CLIENT_ERROR_STATUSES = 400..499

private val HTTP_CLIENT = HttpClient.newHttpClient()

/**
 * Makes an HTTP PUT request.
 *
 * @param uri the URI to make the request to.
 * @param body the request body.
 * @param headers the headers to send with the request.
 * @return the response's status code.
 */
suspend fun httpPut(uri: HttpUri, body: Bytes, headers: Map<String, String> = emptyMap()): Int {
    val request = HttpRequest.newBuilder(URI(uri.intoString()))
        .PUT(HttpRequest.BodyPublishers.ofByteArray(body.copyToByteArray()))
        .apply { headers.forEach { [name, value] -> header(name, value) } }
        .build()

    val response = HTTP_CLIENT.sendAsync(request, HttpResponse.BodyHandlers.discarding()).await()

    return response.statusCode()
}

/**
 * Makes an HTTP GET request.
 *
 * @param uri the URI to make the request to.
 * @return the response's status code and body.
 */
suspend fun httpGet(uri: HttpUri): Pair<Int, Bytes> {
    val request = HttpRequest.newBuilder(URI(uri.intoString())).GET().build()
    val response = HTTP_CLIENT.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray()).await()

    return response.statusCode() to Bytes(response.body())
}
