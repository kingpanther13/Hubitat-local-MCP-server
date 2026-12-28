package support

/**
 * What hubInternalGet throws for an HTTP error answer: the platform's ExecutorHttpResponseException
 * carries the status as response.status, which production reads duck-typed (_httpStatusOf). Message
 * as logged on firmware 2.5.3.149, e.g. a gone app's statusJson: "status code: 404, reason phrase: Not Found".
 */
class HubHttpException extends RuntimeException {
    final Map response

    HubHttpException(int status, String reason = status == 404 ? 'Not Found' : 'Error', String body = null) {
        super("status code: ${status}, reason phrase: ${reason}".toString())
        this.response = body == null ? [status: status] : [status: status, data: body]
    }
}
