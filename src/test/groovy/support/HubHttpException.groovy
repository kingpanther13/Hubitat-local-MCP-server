package support

/**
 * What hubInternalGet throws for an HTTP error answer: the platform's ExecutorHttpResponseException
 * carries the status as response.status, which production reads duck-typed (_httpStatusOf). Message
 * as logged on firmware 2.5.3.149, e.g. a gone app's statusJson: "status code: 404, reason phrase: Not Found".
 */
class HubHttpException extends RuntimeException {
    /** The body of the status read of an app the hub does not have, a 404. */
    static final String NO_APP = '{"userMessage":"This app could not be found. Refresh the Apps list and try again."}'

    final Map response

    HubHttpException(int status, String reason = status == 404 ? 'Not Found' : 'Error', Object data = null) {
        super("status code: ${status}, reason phrase: ${reason}".toString())
        this.response = data == null ? [status: status] : [status: status, data: data]
    }
}
