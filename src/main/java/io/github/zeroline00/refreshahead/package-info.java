/**
 * Refresh-ahead caching on Redis for Spring applications.
 *
 * <p>Each cache has two ages. A value older than <em>refresh-after</em> is still served
 * while one caller reloads it, and Redis deletes it at <em>expire-after</em>. A per-key
 * lock makes sure that an expiring entry does not send every request to the storage at once.
 */
package io.github.zeroline00.refreshahead;
