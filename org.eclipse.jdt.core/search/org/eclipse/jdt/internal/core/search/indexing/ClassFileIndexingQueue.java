/*******************************************************************************
 * Copyright (c) 2026 Nolwenn Doucet and others.
 *
 * This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License 2.0
 * which accompanies this distribution, and is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Contributors:
 *     Nolwenn Doucet - initial API and implementation
 *******************************************************************************/
package org.eclipse.jdt.internal.core.search.indexing;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.eclipse.core.runtime.IPath;
import org.eclipse.jdt.core.search.SearchParticipant;
import org.eclipse.jdt.internal.core.index.Index;
import org.eclipse.jdt.internal.core.search.JavaSearchDocument;

/**
 * Indexes the class files of a library: an executor parses the class files and keeps their index entries,
 * while the thread that gives them to this queue puts their entries into the index, in the order it gave them.
 * <p>
 * The index is written by that thread only, and receives the same entries in the same order as when the class
 * files are indexed one after another, so it does not depend on the number of threads that parse them.
 * </p>
 * <p>
 * A queue is used by one thread, which gives it the class files, then calls {@link #finish()}, and always
 * {@link #close()}.
 * </p>
 */
public final class ClassFileIndexingQueue implements AutoCloseable {

	/**
	 * Number of threads that parse class files for the indexing thread, 0 to parse them in the indexing thread.
	 */
	private static final int THREADS = Integer.getInteger("org.eclipse.jdt.core.indexing.classFileThreads", //$NON-NLS-1$
			Math.min(2, Runtime.getRuntime().availableProcessors() - 1));

	/** Class files parsed ahead of the one whose entries go into the index next, for each thread. */
	private static final int READ_AHEAD = 16;

	private static final Executor POOL = THREADS <= 0 ? null : createPool(THREADS);

	private static Executor createPool(int threads) {
		ThreadPoolExecutor pool = new ThreadPoolExecutor(threads, threads, 1, TimeUnit.MINUTES, new LinkedBlockingQueue<>(),
				Thread.ofPlatform().name("Java indexing class files ", 1).daemon().factory()); //$NON-NLS-1$
		pool.allowCoreThreadTimeOut(true);
		return pool;
	}

	/**
	 * A class file whose index entries are kept until they go into the index.
	 */
	private static final class ClassFileEntries extends JavaSearchDocument {
		/** Removes the entries of the document when it is met in {@link #entries}. */
		private static final char[] REMOVE = new char[0];

		/** Categories followed by their keys, and {@link #REMOVE}, in the order they were given. */
		final ArrayList<char[]> entries = new ArrayList<>();

		ClassFileEntries(String documentPath, byte[] contents, SearchParticipant participant) {
			super(documentPath, contents, participant);
		}

		@Override
		public void addIndexEntry(char[] category, char[] key) {
			this.entries.add(category);
			this.entries.add(key);
		}

		@Override
		public void removeAllIndexEntries() {
			this.entries.add(REMOVE);
		}

		void addTo(Index index) {
			String documentName = index.containerRelativePath(getPath());
			ArrayList<char[]> list = this.entries;
			for (int i = 0, size = list.size(); i < size;) {
				char[] category = list.get(i++);
				if (category == REMOVE) {
					index.remove(documentName);
				} else {
					index.addIndexEntry(category, list.get(i++), documentName);
				}
			}
		}
	}

	private final IndexManager manager;
	private final SearchParticipant participant;
	private final Index index;
	private final IPath indexPath;
	private final Executor executor;
	private final int readAhead;
	private final ArrayDeque<Future<ClassFileEntries>> pending = new ArrayDeque<>();
	private boolean interrupted;

	/**
	 * Returns a queue that gives the class files to the threads that the libraries share, or that indexes them
	 * in the calling thread if the system property {@code org.eclipse.jdt.core.indexing.classFileThreads} is 0.
	 */
	static ClassFileIndexingQueue forLibrary(IndexManager manager, SearchParticipant participant, Index index, IPath indexPath) {
		return new ClassFileIndexingQueue(manager, participant, index, indexPath, POOL, THREADS * READ_AHEAD);
	}

	/**
	 * @param executor parses the class files, or {@code null} to index them in the calling thread as
	 *            {@link IndexManager#indexDocument} does
	 * @param readAhead number of class files given to the executor whose entries are not in the index yet,
	 *            beyond which {@link #add(String, byte[])} waits for the oldest one
	 */
	public ClassFileIndexingQueue(IndexManager manager, SearchParticipant participant, Index index, IPath indexPath,
			Executor executor, int readAhead) {
		this.manager = manager;
		this.participant = participant;
		this.index = index;
		this.indexPath = indexPath;
		this.executor = executor;
		this.readAhead = readAhead;
	}

	/**
	 * Indexes a class file of the library: its entries are in the index when {@link #finish()} returns.
	 *
	 * @param documentPath path of the class file, which the index makes relative to the library
	 * @param contents bytes of the class file
	 */
	public void add(String documentPath, byte[] contents) {
		if (this.executor == null) {
			this.manager.indexDocument(new JavaSearchDocument(documentPath, contents, this.participant), this.participant, this.index, this.indexPath);
			return;
		}
		ClassFileEntries document = new ClassFileEntries(documentPath, contents, this.participant);
		// a search that waits for the index raises the priority of the indexing thread: parse at the same priority
		int priority = Thread.currentThread().getPriority();
		FutureTask<ClassFileEntries> task = new FutureTask<>(() -> {
			Thread thread = Thread.currentThread();
			if (thread.getPriority() != priority)
				thread.setPriority(priority);
			this.participant.indexDocument(document, this.indexPath);
		}, document);
		this.executor.execute(task);
		this.pending.add(task);
		// put into the index the entries that are found, waiting for the oldest only to bound the class files kept
		while (!this.pending.isEmpty() && (this.pending.size() > this.readAhead || this.pending.peek().isDone())) {
			addOldest();
		}
	}

	/**
	 * Waits for the class files given to {@link #add(String, byte[])}, and puts their entries into the index.
	 */
	public void finish() {
		while (!this.pending.isEmpty()) {
			addOldest();
		}
	}

	private void addOldest() {
		ClassFileEntries document = waitFor(this.pending.peek());
		this.pending.poll();
		document.addTo(this.index);
	}

	private ClassFileEntries waitFor(Future<ClassFileEntries> task) {
		while (true) {
			try {
				return task.get();
			} catch (InterruptedException e) {
				// as in ReadWriteMonitor and JobManager, an interrupt does not stop the indexing thread:
				// keep waiting, and leave the thread interrupted when the queue is closed
				this.interrupted = true;
			} catch (ExecutionException e) {
				Throwable cause = e.getCause();
				if (cause instanceof RuntimeException runtimeException)
					throw runtimeException;
				if (cause instanceof Error error)
					throw error;
				throw new IllegalStateException(cause); // a Runnable throws no checked exception
			}
		}
	}

	/**
	 * Forgets the class files whose entries are not in the index yet, and interrupts the calling thread again if it
	 * was interrupted while it waited for a class file.
	 */
	@Override
	public void close() {
		for (Future<ClassFileEntries> task : this.pending) {
			task.cancel(false);
		}
		this.pending.clear();
		if (this.interrupted) {
			this.interrupted = false;
			Thread.currentThread().interrupt();
		}
	}
}
