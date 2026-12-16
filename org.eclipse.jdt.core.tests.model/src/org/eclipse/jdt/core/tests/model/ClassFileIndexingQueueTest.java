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
package org.eclipse.jdt.core.tests.model;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Stream;
import junit.framework.AssertionFailedError;
import junit.framework.Test;
import junit.framework.TestCase;
import junit.framework.TestSuite;
import org.eclipse.core.runtime.IPath;
import org.eclipse.jdt.core.search.IJavaSearchScope;
import org.eclipse.jdt.core.search.SearchDocument;
import org.eclipse.jdt.internal.core.JavaModelManager;
import org.eclipse.jdt.internal.core.index.FileIndexLocation;
import org.eclipse.jdt.internal.core.index.Index;
import org.eclipse.jdt.internal.core.search.JavaSearchParticipant;
import org.eclipse.jdt.internal.core.search.indexing.ClassFileIndexingQueue;

/**
 * Tests that {@link ClassFileIndexingQueue} gives an index the same entries as when the class files of a library
 * are indexed one after another in the indexing thread, whatever the number of threads that parse them and the
 * order in which they finish, and that the indexing thread waits for at most a given number of class files, keeps
 * no entries once closed, sees the exceptions of the threads, and is not stopped by an interrupt.
 */
public class ClassFileIndexingQueueTest extends TestCase {

	private static final long TIMEOUT_SECONDS = 30;
	private static final String LIBRARY = "/lib.jar";

	/** A class file of the library. */
	private record ClassFile(String path, byte[] contents) {
		ClassFile withContents(byte[] newContents) {
			return new ClassFile(this.path, newContents);
		}
	}

	private static List<ClassFile> classFiles;

	private final List<File> files = new ArrayList<>();
	private final List<ExecutorService> executors = new ArrayList<>();

	public static Test suite() {
		return new TestSuite(ClassFileIndexingQueueTest.class);
	}

	public ClassFileIndexingQueueTest(String name) {
		super(name);
	}

	/** The class files of java.util.concurrent, as a library that the threads parse in a different order. */
	private static synchronized List<ClassFile> classFiles() throws IOException {
		if (classFiles == null) {
			Path folder = FileSystems.getFileSystem(URI.create("jrt:/")).getPath("/modules/java.base/java/util/concurrent");
			List<ClassFile> list = new ArrayList<>();
			try (Stream<Path> paths = Files.list(folder)) {
				for (Path path : paths.filter(p -> p.toString().endsWith(".class")).sorted().toList()) {
					list.add(new ClassFile(LIBRARY + IJavaSearchScope.JAR_FILE_ENTRY_SEPARATOR + "java/util/concurrent/" + path.getFileName(),
							Files.readAllBytes(path)));
				}
			}
			classFiles = List.copyOf(list);
		}
		return classFiles;
	}

	@Override
	protected void tearDown() throws Exception {
		Thread.interrupted(); // a test that fails must not leave the next ones interrupted
		for (ExecutorService executor : this.executors) {
			executor.shutdownNow();
			assertTrue("threads still parsing", executor.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS));
		}
		for (File file : this.files) {
			file.delete();
		}
		super.tearDown();
	}

	public void testSameIndexWithOneThread() throws IOException {
		List<ClassFile> library = classFiles();
		Index expected = indexInThisThread(library);
		assertEquals(library.size(), expected.queryDocumentNames(null).length);

		assertSameIndex(expected, index(executor(1), 4, new Participant(_ -> {}), library));
	}

	public void testSameIndexWithTwoThreadsFinishingOutOfOrder() throws IOException {
		assertSameIndexFinishingOutOfOrder(2);
	}

	public void testSameIndexWithFourThreadsFinishingOutOfOrder() throws IOException {
		assertSameIndexFinishingOutOfOrder(4);
	}

	/** Each class file at an even position is parsed only once the next one has been. */
	private void assertSameIndexFinishingOutOfOrder(int threads) throws IOException {
		List<ClassFile> library = classFiles();
		List<String> paths = library.stream().map(ClassFile::path).toList();
		List<CountDownLatch> finished = paths.stream().map(_ -> new CountDownLatch(1)).toList();
		Participant participant = new Participant(path -> {
			int position = paths.indexOf(path);
			if (position % 2 == 0 && position + 1 < paths.size()) {
				await(finished.get(position + 1));
			}
		}, path -> finished.get(paths.indexOf(path)).countDown());

		Index actual = index(executor(threads), 2 * threads, participant, library);

		List<String> order = participant.parsed();
		assertEquals(paths.size(), order.size());
		assertTrue("the second class file must be parsed before the first",
				order.indexOf(paths.get(1)) < order.indexOf(paths.get(0)));
		assertSameIndex(indexInThisThread(library), actual);
	}

	public void testClassFileIndexedAgain() throws IOException {
		List<ClassFile> library = classFiles();
		List<ClassFile> again = List.of(library.get(0), library.get(1), library.get(0).withContents(library.get(2).contents()));

		assertSameIndex(indexInThisThread(again), index(executor(2), 4, new Participant(_ -> {}), again));
	}

	public void testBrokenClassFileIndexedAgain() throws IOException {
		List<ClassFile> library = classFiles();
		ClassFile first = library.get(0);
		List<ClassFile> broken = List.of(first, library.get(1), first.withContents(Arrays.copyOf(first.contents(), 10)));

		Index expected = indexInThisThread(broken);
		assertEquals("the broken class file keeps no entries", 1, expected.queryDocumentNames(null).length);
		assertSameIndex(expected, index(executor(2), 4, new Participant(_ -> {}), broken));
	}

	public void testExceptionWhileParsing() throws IOException {
		List<ClassFile> library = classFiles().subList(0, 20);
		String failing = library.get(5).path();
		IllegalStateException failure = new IllegalStateException("cannot parse " + failing);
		Participant participant = new Participant(path -> {
			if (path.equals(failing))
				throw failure;
		});
		Index actual = newIndex();

		try (ClassFileIndexingQueue queue = queue(executor(2), 4, participant, actual)) {
			for (ClassFile classFile : library) {
				queue.add(classFile.path(), classFile.contents());
			}
			queue.finish();
			fail("the exception of the thread that parsed " + failing + " must be thrown");
		} catch (IllegalStateException e) {
			assertSame(failure, e);
		}

		assertSameIndex(indexInThisThread(library.subList(0, 5)), actual);
	}

	public void testCloseForgetsClassFilesNotInTheIndex() throws Exception {
		List<ClassFile> library = classFiles().subList(0, 3);
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		Participant participant = new Participant(_ -> {
			started.countDown();
			await(release);
		});
		ExecutorService executor = executor(1);
		Index index = newIndex();

		try (ClassFileIndexingQueue queue = queue(executor, 4, participant, index)) {
			for (ClassFile classFile : library) {
				queue.add(classFile.path(), classFile.contents());
			}
			await(started);
		}
		release.countDown();
		executor.shutdown();
		assertTrue(executor.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS));

		assertEquals("only the class file being parsed when the queue was closed is parsed",
				List.of(library.get(0).path()), participant.parsed());
		assertNull("no class file is in the index", index.queryDocumentNames(null));
	}

	public void testReadAhead() throws Exception {
		List<ClassFile> library = classFiles().subList(0, 4);
		CountDownLatch release = new CountDownLatch(1);
		Participant participant = new Participant(path -> {
			if (path.equals(library.get(0).path()))
				await(release);
		});
		Index index = newIndex();
		ClassFileIndexingQueue queue = queue(executor(1), 2, participant, index);
		AtomicInteger added = new AtomicInteger();
		AtomicReference<Throwable> failure = new AtomicReference<>();
		Thread indexing = new Thread(() -> {
			try (queue) {
				for (ClassFile classFile : library) {
					queue.add(classFile.path(), classFile.contents());
					added.incrementAndGet();
				}
				queue.finish();
			} catch (Throwable e) {
				failure.set(e);
			}
		}, "indexing");
		indexing.start();

		waitUntil("the indexing thread waits", () -> indexing.getState() == Thread.State.WAITING && added.get() >= 2);
		assertEquals("class files given before waiting for the first one", 2, added.get());
		release.countDown();
		indexing.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));

		assertFalse(indexing.isAlive());
		assertNull(failure.get());
		assertSameIndex(indexInThisThread(library), index);
	}

	public void testInterruptWhileWaiting() throws IOException {
		List<ClassFile> library = classFiles().subList(0, 1);
		Thread indexing = Thread.currentThread();
		Participant participant = new Participant(_ -> {
			waitUntil("the indexing thread waits", () -> indexing.getState() == Thread.State.WAITING);
			indexing.interrupt();
			waitUntil("the indexing thread waits again",
					() -> !indexing.isInterrupted() && indexing.getState() == Thread.State.WAITING);
		});
		Index index = newIndex();

		try (ClassFileIndexingQueue queue = queue(executor(1), 4, participant, index)) {
			queue.add(library.get(0).path(), library.get(0).contents());
			queue.finish();
		}

		assertTrue("the indexing thread is left interrupted", Thread.interrupted());
		assertSameIndex(indexInThisThread(library), index);
	}

	public void testPriorityOfTheIndexingThread() throws Exception {
		List<ClassFile> library = classFiles().subList(0, 2);
		List<Integer> priorities = Collections.synchronizedList(new ArrayList<>());
		Participant participant = new Participant(_ -> priorities.add(Thread.currentThread().getPriority()));
		ClassFileIndexingQueue queue = queue(executor(1), 4, participant, newIndex());
		AtomicReference<Throwable> failure = new AtomicReference<>();
		Thread indexing = new Thread(() -> {
			try (queue) {
				// as when a search that waits for the index raises the priority of the indexing thread
				for (int i = 0; i < library.size(); i++) {
					Thread.currentThread().setPriority(i == 0 ? Thread.MIN_PRIORITY : Thread.MAX_PRIORITY);
					queue.add(library.get(i).path(), library.get(i).contents());
					queue.finish();
				}
			} catch (Throwable e) {
				failure.set(e);
			}
		}, "indexing");
		indexing.start();
		indexing.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));

		assertNull(failure.get());
		assertEquals(List.of(Thread.MIN_PRIORITY, Thread.MAX_PRIORITY), priorities);
	}

	/**
	 * The participant that indexes Java files, which lets a test act before and after a class file is parsed, and
	 * records the class files in the order their parsing ends.
	 */
	private static final class Participant extends JavaSearchParticipant {
		private final Consumer<String> beforeParsing;
		private final Consumer<String> afterParsing;
		private final List<String> parsed = Collections.synchronizedList(new ArrayList<>());

		Participant(Consumer<String> beforeParsing) {
			this(beforeParsing, _ -> {});
		}

		Participant(Consumer<String> beforeParsing, Consumer<String> afterParsing) {
			this.beforeParsing = beforeParsing;
			this.afterParsing = afterParsing;
		}

		@Override
		public void indexDocument(SearchDocument document, IPath indexPath) {
			String path = document.getPath();
			try {
				this.beforeParsing.accept(path);
				super.indexDocument(document, indexPath);
				this.parsed.add(path);
			} finally {
				this.afterParsing.accept(path); // also when parsing fails, so that no test waits for it
			}
		}

		List<String> parsed() {
			return List.copyOf(this.parsed);
		}
	}

	private ExecutorService executor(int threads) {
		ExecutorService executor = Executors.newFixedThreadPool(threads);
		this.executors.add(executor);
		return executor;
	}

	private Index newIndex() throws IOException {
		File file = File.createTempFile("classFiles", ".index");
		file.delete(); // let the index create it
		this.files.add(file);
		Index index = new Index(new FileIndexLocation(file), LIBRARY, false);
		index.separator = IJavaSearchScope.JAR_FILE_ENTRY_SEPARATOR.charAt(0);
		return index;
	}

	private static ClassFileIndexingQueue queue(ExecutorService executor, int readAhead, Participant participant, Index index) {
		return new ClassFileIndexingQueue(JavaModelManager.getIndexManager(), participant, index, null, executor, readAhead);
	}

	/** Indexes the class files one after another in this thread, as before the queue. */
	private Index indexInThisThread(List<ClassFile> library) throws IOException {
		return index(null, 0, new Participant(_ -> {}), library);
	}

	private Index index(ExecutorService executor, int readAhead, Participant participant, List<ClassFile> library) throws IOException {
		Index index = newIndex();
		try (ClassFileIndexingQueue queue = queue(executor, readAhead, participant, index)) {
			for (ClassFile classFile : library) {
				queue.add(classFile.path(), classFile.contents());
			}
			queue.finish();
		}
		return index;
	}

	/** Saves both indexes, whose files must be the same. */
	private static void assertSameIndex(Index expected, Index actual) throws IOException {
		expected.save();
		actual.save();
		byte[] expectedBytes = Files.readAllBytes(expected.getIndexFile().toPath());
		byte[] actualBytes = Files.readAllBytes(actual.getIndexFile().toPath());
		assertTrue("index files of " + expectedBytes.length + " and " + actualBytes.length + " bytes differ",
				Arrays.equals(expectedBytes, actualBytes));
	}

	private static void await(CountDownLatch latch) {
		try {
			if (!latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
				throw new AssertionFailedError("timed out");
		} catch (InterruptedException e) {
			throw new AssertionFailedError("interrupted");
		}
	}

	private static void waitUntil(String what, BooleanSupplier condition) {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() - deadline > 0)
				throw new AssertionFailedError("timed out until " + what);
			try {
				Thread.sleep(1);
			} catch (InterruptedException e) {
				throw new AssertionFailedError("interrupted until " + what);
			}
		}
	}
}
