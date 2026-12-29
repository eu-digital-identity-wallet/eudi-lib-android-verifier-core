/*
 * Copyright (c) 2025 European Commission
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package eu.europa.ec.eudi.verifier.core.statium

import eu.europa.ec.eudi.statium.Status
import eu.europa.ec.eudi.statium.VerifyStatusListTokenJwtSignature
import eu.europa.ec.eudi.verifier.core.response.DeviceResponse
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Interface for resolving the status of documentsClaims in a device response.
 *
 * The status resolver performs validation against status list services to
 * determine if documentsClaims are valid, revoked, or suspended.
 */
interface DocumentStatusResolver {

    /**
     * Resolves the status of all documentsClaims in the given device response.
     *
     * This process includes:
     * 1. Extracting document data from the CBOR-encoded response
     * 2. Parsing issuerAuth data to find status references
     * 3. Retrieving and validating status list tokens
     * 4. Determining the current status for each document
     *
     * The documents are checked concurrently, at most 8 at the same time; further documents wait
     * for their turn. A status list that does not answer fails only the result of its own document.
     *
     * The results are returned when all checks have ended. The time limit for each status list is
     * set in the HTTP client; the default HTTP client has a request and a socket timeout of
     * 30 seconds. With the Android engine of ktor, set both: a status list that stops in the middle
     * of its answer is ended by the socket timeout only.
     *
     * @param response The device response containing documentsClaims whose status needs to be resolved
     * @return A list of [Result] objects containing the [Status] of each document or an error,
     * in the order of the documents in the response
     */
    suspend fun resolveStatus(response: DeviceResponse): List<Result<Status>>

    /**
     * Resolves the status of a single document in the given device response.
     *
     * Only the status list of this document is contacted. Use this to leave out documents whose
     * status list should not be contacted, e.g. because their issuer is not trusted.
     *
     * The default implementation contacts no status list and returns a failure with an
     * [UnsupportedOperationException], so that existing implementations of this interface still compile.
     *
     * @param response The device response containing the document
     * @param documentIndex The index of the document in the documents of the response
     * @return A [Result] containing the [Status] of the document or an error
     * @throws IllegalArgumentException if the response has no document at [documentIndex]
     */
    suspend fun resolveStatus(response: DeviceResponse, documentIndex: Int): Result<Status> =
        Result.failure(UnsupportedOperationException("Resolving a single document is not supported"))

    companion object {

        /**
         * Creates an instance of [DocumentStatusResolver]
         *
         * @param ktorHttpClient an [HttpClient] instance; its timeouts limit the time for each status list
         * @param verifySignature a function to verify the status list token signature; it can be
         * called for several documents at the same time
         * @param allowedClockSkew the allowed clock skew for the verification
         */
        operator fun invoke(
            verifySignature: VerifyStatusListTokenJwtSignature,
            ktorHttpClient: HttpClient = defaultHttpClient(),
            allowedClockSkew: Duration = Duration.ZERO,
        ): DocumentStatusResolver {
            return DocumentStatusResolverImpl(
                verifySignature,
                allowedClockSkew,
                ktorHttpClient
            )
        }

        /**
         * Creates an instance of [DocumentStatusResolver] using a builder
         *
         * @param block a lambda function with a [Builder] as receiver to configure the resolver
         * @return a [DocumentStatusResolver] instance
         */
        operator fun invoke(block: Builder.() -> Unit): DocumentStatusResolver {
            return Builder().apply(block).build()
        }

        private fun defaultHttpClient() = HttpClient {
            install(HttpTimeout) {
                requestTimeoutMillis = 30.seconds.inWholeMilliseconds
                // the Android engine blocks while it reads, only the socket timeout ends that
                socketTimeoutMillis = 30.seconds.inWholeMilliseconds
            }
        }
    }

    /**
     * Builder for [DocumentStatusResolver]
     * It allows to set the parameters for the resolver; it builds a [DocumentStatusResolverImpl]
     *
     * @property verifySignature a function to verify the status list token signature; default is [VerifyStatusListTokenSignature.x5c]
     * @property ktorHttpClient an [HttpClient] instance; default is an [HttpClient] with a request and a socket timeout of 30 seconds
     * @property allowedClockSkew the allowed clock skew for the verification; default is [Duration.ZERO]
     * @property extractor an instance of [StatusReferenceExtractor] to extract the status reference from the document; default is [DefaultStatusReferenceExtractor]
     */
    class Builder {

        var verifySignature: VerifyStatusListTokenJwtSignature = VerifyStatusListTokenJwtSignature { _, _ ->
            Result.success(Unit)
        }
        var ktorHttpClient: HttpClient = defaultHttpClient()
        var allowedClockSkew: Duration = Duration.ZERO

        /**
         * Sets the function to verify the status list token signature
         * @param verifySignature a function to verify the status list token signature
         * @return the builder instance
         */
        fun withVerifySignature(verifySignature: VerifyStatusListTokenJwtSignature) = apply {
            this.verifySignature = verifySignature
        }

        /**
         * Sets the instance of [HttpClient]
         * @param ktorHttpClient an [HttpClient] instance; its timeouts limit the time for each status list
         * @return the builder instance
         */
        fun withKtorHttpClient(ktorHttpClient: HttpClient) = apply {
            this.ktorHttpClient = ktorHttpClient
        }

        /**
         * Sets the allowed clock skew for the verification
         * @param allowedClockSkew the allowed clock skew for the verification
         * @return the builder instance
         */
        fun withAllowedClockSkew(allowedClockSkew: Duration) = apply {
            this.allowedClockSkew = allowedClockSkew
        }

        /**
         * Builds the [DocumentStatusResolver] instance
         */
        fun build(): DocumentStatusResolver {
            return DocumentStatusResolverImpl(
                verifySignature,
                allowedClockSkew,
                ktorHttpClient,
            )
        }
    }
}
