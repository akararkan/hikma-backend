/**
 * CQRS + FlexAPI — the Nibras convention for new backend features.
 *
 * <h2>Shape of a slice</h2>
 * <pre>
 * feature/
 *   FooContracts.java    records: Command / Query, each carrying @FlexEndpoint  (the endpoint contract)
 *   FooHandlers.java     CommandHandler / QueryHandler beans, authorization via @PreAuthorize
 *   Foo.java             Spring Data JDBC aggregate (@Table) — no ORM
 *   FooRepository.java   ListCrudRepository + @Query SQL
 *   FooDto.java          API response record
 *   FooMapper.java       DtoMapper&lt;Foo, FooDto&gt;
 * </pre>
 *
 * <h2>Request flow</h2>
 * <pre>
 * HTTP → FlexApiDispatcher   builds the record: body &lt; query string &lt; path vars &lt; @CurrentUser
 *      → Mediator            Bean Validation, then a read-write (command) or read-only (query) transaction
 *      → Handler             @PreAuthorize, business logic, repository
 *      → DtoMapper           domain → DTO, written back as JSON
 * </pre>
 *
 * <p>Errors (validation, 401/403, not found) flow through the existing
 * {@code GlobalExceptionHandler}, so the wire format is identical to the
 * controller-based modules. Reference slice: {@code admin/logs/views}.</p>
 */
package ak.dev.nibras.app.cqrs;
