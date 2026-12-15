package ortus.boxlang.lsp.workspace;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

import org.eclipse.lsp4j.DidChangeWatchedFilesRegistrationOptions;
import org.eclipse.lsp4j.FileSystemWatcher;
import org.eclipse.lsp4j.Registration;
import org.eclipse.lsp4j.RegistrationParams;
import org.eclipse.lsp4j.Unregistration;
import org.eclipse.lsp4j.UnregistrationParams;
import org.eclipse.lsp4j.WatchKind;
import org.eclipse.lsp4j.WorkspaceFolder;
import org.eclipse.lsp4j.services.LanguageClient;

import io.methvin.watcher.DirectoryChangeEvent;
import io.methvin.watcher.DirectoryWatcher;
import ortus.boxlang.lsp.App;

/** Owns exactly one source of config watching for a language server connection. */
public final class ConfigFileWatcher implements AutoCloseable {

	private static final String								METHOD			= "workspace/didChangeWatchedFiles";
	private static final Map<String, String>				CONFIG_GLOBS	= Map.of(
	    ".bxlint.json", "**/.bxlint.json",
	    "boxlang.json", "boxlang.json",
	    ".gitignore", "**/.gitignore",
	    ".bxformat.json", "**/.bxformat.json",
	    ".cfformat.json", "**/.cfformat.json" );

	private final Function<URI, CompletableFuture<Void>>	onChange;
	private List<Path>										roots			= List.of();
	private LanguageClient									client;
	private String											registrationId;
	private boolean											registered;
	private boolean											started;
	private boolean											closed;
	private DirectoryWatcher								fallback;
	private Thread											worker;

	public ConfigFileWatcher( Function<URI, CompletableFuture<Void>> onChange ) {
		this.onChange = onChange;
	}

	public synchronized void start( List<WorkspaceFolder> folders, LanguageClient client, boolean supportsDynamicRegistration ) {
		if ( started || closed ) {
			return;
		}
		started		= true;
		this.client	= client;
		List<Path> paths = new ArrayList<>();
		if ( folders != null ) {
			for ( WorkspaceFolder folder : folders ) {
				try {
					Path root = Path.of( URI.create( folder.getUri() ) ).toAbsolutePath().normalize();
					if ( Files.isDirectory( root ) && !paths.contains( root ) ) {
						paths.add( root );
					}
				} catch ( RuntimeException e ) {
					// Client-owned watching can still work for a non-local URI even when
					// this JVM has no filesystem provider for it.
					App.logger.warn( "Cannot watch workspace folder locally: {}", folder.getUri(), e );
				}
			}
		}
		roots = List.copyOf( paths );

		if ( !supportsDynamicRegistration || client == null ) {
			startFallback();
			return;
		}

		List<FileSystemWatcher> watchers = CONFIG_GLOBS.values().stream().map( glob -> {
			FileSystemWatcher watcher = new FileSystemWatcher();
			watcher.setGlobPattern( glob );
			watcher.setKind( WatchKind.Create + WatchKind.Change + WatchKind.Delete );
			return watcher;
		} ).toList();
		registrationId = UUID.randomUUID().toString();
		Registration registration = new Registration( registrationId, METHOD, new DidChangeWatchedFilesRegistrationOptions( watchers ) );
		try {
			client.registerCapability( new RegistrationParams( List.of( registration ) ) )
			    .whenComplete( ( ignored, failure ) -> registrationCompleted( failure ) );
		} catch ( RuntimeException e ) {
			registrationCompleted( e );
		}
	}

	private synchronized void registrationCompleted( Throwable failure ) {
		if ( failure == null ) {
			registered = true;
			if ( closed ) {
				unregisterClientWatcher();
			} else {
				App.logger.info( "Config file watching delegated to the language client" );
			}
		} else {
			registrationId = null;
			if ( !closed ) {
				App.logger.warn( "Client config watcher registration failed; starting server-side fallback", failure );
				startFallback();
			}
		}
	}

	private void startFallback() {
		if ( closed || fallback != null || roots.isEmpty() ) {
			return;
		}
		try {
			// directory-watcher selects FSEvents on macOS and the JDK's native-backed
			// WatchService elsewhere. Do not hash the contents of unrelated workspace files.
			fallback = DirectoryWatcher.builder().paths( roots ).fileHashing( false ).logger( App.logger )
			    .listener( event -> {
				    if ( event.eventType() == DirectoryChangeEvent.EventType.OVERFLOW ) {
					    App.logger.warn( "Config watcher overflow; filesystem events may have been lost" );
				    } else if ( !event.isDirectory() ) {
					    configChanged( event.path() );
				    }
			    } ).build();
			CompletableFuture<Void> watching = fallback.watchAsync(
			    task -> worker = Thread.ofPlatform().daemon().name( "boxlang-lsp-config-watcher" ).start( task ) );
			watching.whenComplete( ( ignored, failure ) -> {
				if ( failure != null ) {
					App.logger.warn( "Server-side config watcher failed", failure );
					closeFallback();
				}
			} );
			if ( !watching.isCompletedExceptionally() ) {
				App.logger.info( "Started server-side config watching for {}", roots );
			}
		} catch ( IOException | RuntimeException | LinkageError e ) {
			// In particular, do not silently fall back to JDK polling if macOS native
			// initialization fails. Keep the error visible instead of recreating high idle CPU.
			App.logger.warn( "Unable to start server-side config watching", e );
			closeFallback();
		}
	}

	private synchronized void configChanged( Path path ) {
		if ( closed || path == null || path.getFileName() == null
		    || !CONFIG_GLOBS.containsKey( path.getFileName().toString().toLowerCase( Locale.ROOT ) ) ) {
			return;
		}
		try {
			onChange.apply( path.toUri() ).exceptionally( failure -> {
				App.logger.warn( "Unable to reload changed config {}", path, failure );
				return null;
			} );
		} catch ( RuntimeException e ) {
			App.logger.warn( "Unable to reload changed config {}", path, e );
		}
	}

	private void unregisterClientWatcher() {
		if ( !registered ) {
			return;
		}
		registered = false;
		try {
			client.unregisterCapability( new UnregistrationParams( List.of( new Unregistration( registrationId, METHOD ) ) ) )
			    .exceptionally( failure -> {
				    App.logger.warn( "Unable to unregister client config watcher", failure );
				    return null;
			    } );
		} catch ( RuntimeException e ) {
			App.logger.warn( "Unable to unregister client config watcher", e );
		}
	}

	private void closeFallback() {
		if ( fallback != null ) {
			try {
				fallback.close();
			} catch ( IOException e ) {
				App.logger.warn( "Unable to close server-side config watcher", e );
			}
		}
	}

	@Override
	public void close() {
		Thread thread;
		synchronized ( this ) {
			if ( closed ) {
				return;
			}
			closed = true;
			unregisterClientWatcher();
			thread = worker;
		}
		closeFallback();
		if ( thread != null && thread != Thread.currentThread() ) {
			thread.interrupt();
			try {
				thread.join( 2_000 );
			} catch ( InterruptedException e ) {
				Thread.currentThread().interrupt();
			}
		}
	}
}
