package ortus.boxlang.lsp;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.eclipse.lsp4j.ClientCapabilities;
import org.eclipse.lsp4j.DidChangeWatchedFilesCapabilities;
import org.eclipse.lsp4j.DidChangeWatchedFilesParams;
import org.eclipse.lsp4j.DidChangeWatchedFilesRegistrationOptions;
import org.eclipse.lsp4j.FileChangeType;
import org.eclipse.lsp4j.FileEvent;
import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.InitializedParams;
import org.eclipse.lsp4j.Registration;
import org.eclipse.lsp4j.WorkspaceClientCapabilities;
import org.eclipse.lsp4j.WorkspaceFolder;
import org.eclipse.lsp4j.services.LanguageClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.gson.JsonObject;

import ortus.boxlang.lsp.formatting.FormatterConfigResolver;
import ortus.boxlang.lsp.formatting.FormattingCapabilityCoordinator;
import ortus.boxlang.lsp.lint.LintConfigLoader;
import ortus.boxlang.lsp.workspace.ProjectContextProvider;

/**
 * Exercises the real server lifecycle and real filesystem events. The editor is
 * simulated so capability registration can be accepted or rejected asynchronously.
 */
@Isolated( "ProjectContextProvider is a singleton and legacy watcher threads must be cleaned up between scenarios" )
class LanguageServerConfigWatchingTest extends BaseTest {

	private static final String						WATCHED_FILES_METHOD	= "workspace/didChangeWatchedFiles";

	@TempDir
	Path											tempDir;

	private final ProjectContextProvider			provider				= ProjectContextProvider.getInstance();
	private final BlockingQueue<Path>				invalidations			= new LinkedBlockingQueue<>();
	private final CompletableFuture<Registration>	registrationRequested	= new CompletableFuture<>();
	private CompletableFuture<Void>					registrationResponse;
	private LanguageClient							client;
	private LanguageServer							server;
	private FormatterConfigResolver					resolver;
	private Path									config;
	private List<WorkspaceFolder>					savedFolders;
	private UserSettings							savedSettings;
	private FormatterConfigResolver					savedResolver;
	private FormattingCapabilityCoordinator			savedCoordinator;
	private Set<Thread>								preexistingThreads;

	@BeforeEach
	void setUp() throws Exception {
		savedFolders		= provider.getWorkspaceFolders();
		savedSettings		= provider.getUserSettings();
		savedResolver		= provider.getFormatterConfigResolver();
		savedCoordinator	= provider.getFormattingCapabilityCoordinator();
		preexistingThreads	= Thread.getAllStackTraces().keySet();
		provider.setWorkspaceFolders( List.of() );
		LintConfigLoader.invalidate();

		config		= Files.writeString( tempDir.resolve( ".bxformat.json" ), "{}" );
		resolver	= spy( new FormatterConfigResolver() );
		doAnswer( invocation -> {
			Object result = invocation.callRealMethod();
			invalidations.add( invocation.getArgument( 0, Path.class ) );
			return result;
		} ).when( resolver ).invalidate( any( Path.class ) );
		provider.setFormatterConfigResolver( resolver );

		registrationResponse	= CompletableFuture.completedFuture( null );
		client					= mock( LanguageClient.class );
		JsonObject settings = new JsonObject();
		settings.addProperty( "enableBackgroundParsing", false );
		when( client.configuration( any() ) ).thenReturn( CompletableFuture.completedFuture( List.<Object>of( settings, new JsonObject() ) ) );
		when( client.registerCapability( any() ) ).thenAnswer( invocation -> {
			org.eclipse.lsp4j.RegistrationParams params = invocation.getArgument( 0 );
			for ( Registration registration : params.getRegistrations() ) {
				if ( WATCHED_FILES_METHOD.equals( registration.getMethod() ) ) {
					registrationRequested.complete( registration );
					return registrationResponse;
				}
			}
			return CompletableFuture.completedFuture( null );
		} );
		when( client.unregisterCapability( any() ) ).thenReturn( CompletableFuture.completedFuture( null ) );
		server = new LanguageServer();
		server.connect( client );
	}

	@AfterEach
	void tearDown() throws Exception {
		try {
			if ( server != null ) {
				server.shutdown().get( 5, TimeUnit.SECONDS );
			}
		} finally {
			// The unfixed server never stops these non-daemon threads. Interrupt only
			// legacy workers created by this scenario, not another test's resources.
			for ( Thread thread : newLegacyWatcherThreads() ) {
				thread.interrupt();
				thread.join( 2_000 );
			}
			provider.setWorkspaceFolders( savedFolders );
			provider.setUserSettings( savedSettings );
			provider.setFormatterConfigResolver( savedResolver );
			provider.setFormattingCapabilityCoordinator( savedCoordinator );
			provider.setLanguageClient( null );
			LintConfigLoader.invalidate();
		}
	}

	@Test
	void successfulClientRegistrationLeavesFilesystemWatchingToTheClient() throws Exception {
		startServer( true );
		Registration								registration	= registrationRequested.get( 5, TimeUnit.SECONDS );
		DidChangeWatchedFilesRegistrationOptions	options			= ( DidChangeWatchedFilesRegistrationOptions ) registration.getRegisterOptions();
		assertThat( options.getWatchers().stream().map( watcher -> watcher.getGlobPattern().getLeft() ).toList() )
		    .containsAtLeast( "**/.bxlint.json", "boxlang.json", "**/.gitignore", "**/.bxformat.json", "**/.cfformat.json" );
		assertTrue( options.getWatchers().stream().allMatch( watcher -> Integer.valueOf( 7 ).equals( watcher.getKind() ) ),
		    "The client must be asked to forward creates, changes, and deletes" );

		assertNoLocalConfigEvents( "A client-owned watch must not also run a server-side filesystem watcher" );
	}

	@ParameterizedTest( name = "dynamicRegistration={0}" )
	@ValueSource( booleans = { false } )
	@NullSource
	void clientsWithoutDynamicRegistrationStillReceiveFilesystemConfigChanges( Boolean dynamicRegistration ) throws Exception {
		startServer( dynamicRegistration );

		awaitLocalConfigEvent();
		assertThat( registrationRequested.isDone() ).isFalse();
		assertConfigDeletionChangesResolvedFormatter();
	}

	@Test
	void asynchronousRegistrationRejectionActivatesTheFallbackOnlyAfterRejection() throws Exception {
		registrationResponse = new CompletableFuture<>();
		startServer( true );
		registrationRequested.get( 5, TimeUnit.SECONDS );

		assertNoLocalConfigEvents( "Do not start a fallback while the client's registration response is still pending" );
		registrationResponse.completeExceptionally( new UnsupportedOperationException( "Client rejected file watching" ) );

		awaitLocalConfigEvent();
		assertConfigDeletionChangesResolvedFormatter();
	}

	@Test
	void shutdownStopsFallbackConfigEventsWithoutWaitingForProcessExit() throws Exception {
		registrationResponse = CompletableFuture.failedFuture( new UnsupportedOperationException( "Client rejected file watching" ) );
		startServer( true );
		registrationRequested.get( 5, TimeUnit.SECONDS );
		awaitLocalConfigEvent();

		server.shutdown().get( 5, TimeUnit.SECONDS );
		// Let any event already delivered before shutdown settle before editing again.
		Thread.sleep( 200 );
		invalidations.clear();
		assertNoLocalConfigEvents( "shutdown must close the fallback instead of continuing to refresh config state" );
		assertThat( newLegacyWatcherThreads() ).isEmpty();
	}

	@ParameterizedTest( name = "late registration accepted={0}" )
	@ValueSource( booleans = { true, false } )
	void lateRegistrationResponsesCannotRestartWatchingAfterShutdown( boolean accepted ) throws Exception {
		registrationResponse = new CompletableFuture<>();
		startServer( true );
		Registration registration = registrationRequested.get( 5, TimeUnit.SECONDS );

		server.shutdown().get( 5, TimeUnit.SECONDS );
		if ( accepted ) {
			registrationResponse.complete( null );
			verify( client ).unregisterCapability( org.mockito.ArgumentMatchers.argThat( params -> params.getUnregisterations().stream().anyMatch(
			    unregistration -> registration.getId().equals( unregistration.getId() ) && WATCHED_FILES_METHOD.equals( unregistration.getMethod() ) ) ) );
		} else {
			registrationResponse.completeExceptionally( new UnsupportedOperationException( "Client rejected file watching after shutdown" ) );
		}

		assertNoLocalConfigEvents( "A late registration response must not reactivate watching after shutdown" );
	}

	@Test
	void clientNotificationsContinueToInvalidateRealFormatterConfigState() throws Exception {
		Path	document	= tempDir.resolve( "Example.bx" );
		Path	alternate	= Files.writeString( tempDir.resolve( ".cfformat.json" ), "{}" );
		startServer( false );

		// No disk writes occur during this loop: a local watcher cannot make a
		// broken client-notification path appear to work.
		for ( FileChangeType type : List.of( FileChangeType.Created, FileChangeType.Changed, FileChangeType.Deleted ) ) {
			server.getWorkspaceService().didChangeWatchedFiles( new DidChangeWatchedFilesParams(
			    List.of( new FileEvent( config.toUri().toString(), type ) ) ) );
			assertThat( invalidations.poll( 1, TimeUnit.SECONDS ) ).isEqualTo( config );
		}
		assertThat( resolver.resolveConfigPath( document, tempDir ).orElseThrow() ).isEqualTo( config );

		Files.delete( config );
		server.getWorkspaceService().didChangeWatchedFiles( new DidChangeWatchedFilesParams(
		    List.of( new FileEvent( config.toUri().toString(), FileChangeType.Deleted ) ) ) );

		assertThat( resolver.resolveConfigPath( document, tempDir ).orElseThrow() ).isEqualTo( alternate );
	}

	@Test
	@EnabledOnOs( OS.MAC )
	void macOsFallbackWatchesConfigWithoutStartingTheJdkPollingThread() throws Exception {
		// Rejection reaches the legacy Java watcher even before unsupported-client
		// fallback is implemented, so this also detects the existing macOS backend.
		registrationResponse = CompletableFuture.failedFuture( new UnsupportedOperationException( "Client rejected file watching" ) );
		startServer( true );
		registrationRequested.get( 5, TimeUnit.SECONDS );
		awaitLocalConfigEvent();
		assertConfigDeletionChangesResolvedFormatter();

		List<String> pollingThreads = Thread.getAllStackTraces().keySet().stream()
		    .filter( thread -> !preexistingThreads.contains( thread ) && thread.isAlive() )
		    .filter( thread -> "FileSystemWatcher".equals( thread.getName() ) )
		    .map( Thread::getName ).toList();
		assertThat( pollingThreads ).isEmpty();
	}

	private void startServer( Boolean dynamicRegistration ) throws Exception {
		WorkspaceClientCapabilities workspaceCapabilities = new WorkspaceClientCapabilities();
		workspaceCapabilities.setConfiguration( true );
		if ( dynamicRegistration != null ) {
			DidChangeWatchedFilesCapabilities watchedFiles = new DidChangeWatchedFilesCapabilities();
			watchedFiles.setDynamicRegistration( dynamicRegistration );
			workspaceCapabilities.setDidChangeWatchedFiles( watchedFiles );
		}
		ClientCapabilities capabilities = new ClientCapabilities();
		capabilities.setWorkspace( workspaceCapabilities );
		InitializeParams params = new InitializeParams();
		params.setCapabilities( capabilities );
		params.setWorkspaceFolders( List.of( new WorkspaceFolder( tempDir.toUri().toString(), "config-watching" ) ) );
		server.initialize( params ).get( 5, TimeUnit.SECONDS );
		server.initialized( new InitializedParams() );
	}

	private void awaitLocalConfigEvent() throws Exception {
		// Repeated distinct writes avoid assuming that an asynchronous backend is
		// already listening when initialized() returns. No editor notification is sent.
		long deadline = System.nanoTime() + Duration.ofSeconds( 6 ).toNanos();
		for ( int revision = 0; System.nanoTime() < deadline; revision++ ) {
			Files.writeString( config, "{\"indentSize\":" + ( revision + 2 ) + "}" );
			Path changed = invalidations.poll( 150, TimeUnit.MILLISECONDS );
			if ( config.equals( changed ) ) {
				return;
			}
		}
		throw new AssertionError( "Filesystem config edits never reached the config reload handler without client notifications" );
	}

	private void assertNoLocalConfigEvents( String message ) throws Exception {
		// Observe longer than the macOS JDK's two-second directory polling interval.
		long deadline = System.nanoTime() + Duration.ofSeconds( 3 ).toNanos();
		for ( int revision = 0; System.nanoTime() < deadline; revision++ ) {
			Files.writeString( config, "{\"indentSize\":" + ( revision + 2 ) + "}" );
			assertNull( invalidations.poll( 150, TimeUnit.MILLISECONDS ), message );
		}
	}

	private void assertConfigDeletionChangesResolvedFormatter() throws Exception {
		Path	document	= tempDir.resolve( "Example.bx" );
		Path	alternate	= Files.writeString( tempDir.resolve( ".cfformat.json" ), "{}" );
		assertThat( resolver.resolveConfigPath( document, tempDir ).orElseThrow() ).isEqualTo( config );
		Files.delete( config );

		long deadline = System.nanoTime() + Duration.ofSeconds( 6 ).toNanos();
		while ( System.nanoTime() < deadline ) {
			if ( resolver.resolveConfigPath( document, tempDir ).orElseThrow().equals( alternate ) ) {
				return;
			}
			Thread.sleep( 25 );
		}
		assertThat( resolver.resolveConfigPath( document, tempDir ).orElseThrow() ).isEqualTo( alternate );
	}

	private Set<Thread> newLegacyWatcherThreads() {
		return Thread.getAllStackTraces().keySet().stream()
		    .filter( thread -> !preexistingThreads.contains( thread ) && thread.isAlive() )
		    .filter( thread -> "boxlang-lsp-config-watcher".equals( thread.getName() ) )
		    .collect( Collectors.toSet() );
	}
}
