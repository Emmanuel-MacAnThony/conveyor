/**
 * REST pieces that aren't tied to one service: the shared error shape, its error
 * handler and the body-size filter. The api scans this package; the queue imports only the
 * error handler (the filter is the customer limit).
 */
package dev.conveyor.internal.api.rest.common;
