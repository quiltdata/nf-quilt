/*
 * Copyright 2022, Quilt Data Inc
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
package nextflow.quilt

import nextflow.Session
import nextflow.trace.TraceObserver

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.Lock
import java.util.concurrent.locks.ReentrantLock

import groovy.transform.CompileStatic
import groovy.util.logging.Slf4j

/**
 * Plugin observer of workflow events
 *
 * @author Ernest Prabhakar <ernest@quiltdata.io>
 */
@Slf4j
@CompileStatic
class QuiltObserver implements TraceObserver {

    private Session session
    private String workDir

    final private Lock lock = new ReentrantLock() // Need this because of threads
    // Is this overkill? Do we ever have more than one output URI per run?
    final private Map<String,QuiltPathify> publishedPaths = [:]
    // package key -> number of published files that could not be added to it
    final private Map<String,Integer> failedCopies = [:]
    // failedCopies key for a file that failed before its package was known
    static final String UNKNOWN_PACKAGE = ''
    // Set (without allocating) if a failure could not even be recorded
    private volatile boolean failureUnrecorded = false
    // An inconclusive bucket check (throttling, 5xx, network) is retried on
    // later files, up to this many times; after that the bucket isn't checked
    static final int MAX_BUCKET_CHECKS = 3
    // bucket -> access result, remembered for the rest of the run
    final private Map<String,Boolean> bucketAccess = new ConcurrentHashMap<>()
    // bucket -> inconclusive checks so far
    final private Map<String,Integer> bucketCheckFailures = new ConcurrentHashMap<>()

    /**
     * Check each bucket once per run, not once per published file.
     *
     * The check is only an early-out for buckets S3 definitely refuses
     * (403/404); those files are skipped. An inconclusive check lets the file
     * through, so a transient error never drops an output from the package:
     * every output is HEADed again when the package is pushed, and the push
     * is refused if any can't be read. Inconclusive checks are retried on
     * later files, up to MAX_BUCKET_CHECKS, then the bucket isn't checked.
     *
     * The S3 call runs outside any lock, so concurrent first publishes to a
     * bucket may each check it; the first stored result wins.
     */
    boolean isBucketAccessible(QuiltPathify pathify) {
        String bucket = pathify.path?.getBucket() ?: ''
        Boolean known = bucketAccess.get(bucket)
        if (known != null) {
            return known
        }
        Boolean result
        try {
            result = checkBucket(pathify)
        } catch (Exception e) {
            log.warn("isBucketAccessible: could not check bucket `$bucket`: $e")
            result = null
        }
        if (result == null) {
            int failures = bucketCheckFailures.merge(bucket, 1) { Integer a, Integer b -> a + b }
            if (failures < MAX_BUCKET_CHECKS) {
                return true
            }
            log.warn("isBucketAccessible: no longer checking bucket `$bucket` after $failures inconclusive checks; " +
                'its outputs are still verified when the package is pushed')
            result = true
        }
        Boolean stored = bucketAccess.putIfAbsent(bucket, result)
        return stored != null ? stored : result
    }

    // One S3 check; separate so tests can script the results
    protected Boolean checkBucket(QuiltPathify pathify) {
        return pathify.bucketAccess()
    }

    int countCheckedBuckets() {
        return bucketAccess.size()
    }

    boolean checkExtractedPath(QuiltPathify pathify) {
        String key = pathify.pkgKey()
        if (key in publishedPaths) {
            return true
        }
        addPublishedPath(key, pathify)
        return false
    }

    void addPublishedPath(String key, QuiltPathify pathify) {
        lock.lock()
        try {
            publishedPaths[key] = pathify
        } finally {
            lock.unlock()
        }
    }

    int countPublishedPaths() {
        return publishedPaths.size()
    }

    /*
     * Packaging must never fail the workflow. Nextflow aborts the run when a
     * publish callback throws anything but an Exception (PublishDir catches
     * Throwable and aborts unless `failOnError` is off), and does not guard
     * onFlowCreate at all. So every callback catches Throwable, logs it at
     * ERROR, and carries on; a package that may be missing outputs because
     * of it is not pushed. The handlers themselves can fail (e.g. logging
     * after an OutOfMemoryError), so they record before logging, and never
     * throw.
     */

    @Override
    void onFlowCreate(Session session) {
        try {
            log.info("`onFlowCreate` $session")
            this.session = session
            this.workDir = session.config.workDir
        } catch (Throwable e) {
            this.session = null
            reportError('onFlowCreate: nf-quilt could not start; no packages will be pushed for this run', e)
        }
    }

    @Override
    void onFilePublish(Path destination, Path source) {
        // Path source may be null, won't work with older versions of Nextflow
        QuiltPathify pathify = null
        try {
            log.info("onFilePublish.dest:$destination <- src:$source")
            if (session == null) {
                log.warn('onFilePublish: no session intialized')
                return
            }
            if (!QuiltPathify.isPackageable(destination)) {
                log.debug("onFilePublish: skipping non-S3 destination $destination")
                return
            }
            pathify = makePathify(destination)
            publishFile(pathify, destination, source)
        } catch (Throwable e) {
            try {
                failedPublish(destination, pathify, e)
            } catch (Throwable ignored) {
                // couldn't record which package failed: push none
                failureUnrecorded = true
            }
        }
    }

    protected QuiltPathify makePathify(Path destination) {
        return new QuiltPathify(destination)
    }

    /**
     * A published file nf-quilt failed on. For an `s3://` outdir the observer
     * is what adds the file to its package, so the package is not pushed. If
     * the file can't be traced to a package, no package is: a package's first
     * file may have come from a `quilt+s3://` outdir, so any could be missing it.
     * (A `quilt+s3://` file is already in its package's staging folder.)
     */
    void failedPublish(Path destination, QuiltPathify pathify, Throwable e) {
        // Record first: logging is what's likeliest to fail again
        String key = failedPackageKey(destination, pathify)
        if (key != null) {
            recordFailedCopy(key)
        }
        reportError("onFilePublish: could not package $destination; the workflow continues", e)
    }

    // The package to hold back for a failed file, or null if none needs to be
    static String failedPackageKey(Path destination, QuiltPathify pathify) {
        try {
            if (pathify != null) {
                return pathify.isOverlay ? pathify.pkgKey() : null
            }
            return destination.toUri().getScheme() == 's3' ? UNKNOWN_PACKAGE : null
        } catch (Throwable ignored) {
            // can't tell which package (or kind of outdir): block every package
            return UNKNOWN_PACKAGE
        }
    }

    // Log an error; never throws
    static void reportError(String msg, Throwable e) {
        try {
            /* groovylint-disable-next-line Instanceof */
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt()
            }
            log.error(msg, e)
        } catch (Throwable ignored) {
            // nothing left to do safely; never let packaging abort the run
        }
    }

    void publishFile(QuiltPathify pathify, Path destination, Path source) {
        if (!isBucketAccessible(pathify)) {
            log.debug("onFilePublish.isBucketAccessible[false]: $pathify")
            // If other outputs of this package were (or are being) added, don't
            // push it partial. Harmless otherwise: only published packages are pushed.
            if (pathify.isOverlay) {
                recordFailedCopy(pathify.pkgKey())
            }
            return
        }
        if (pathify.isOverlay) {
            addOverlay(pathify, destination, source)
        }
        checkExtractedPath(pathify)
    }

    /**
     * Add a file published to a plain (non-Quilt) S3 outdir to its package, so
     * the package pushed at the end of the run contains the run's outputs, not
     * just nf-quilt's generated files. The package references the published
     * objects in place; nothing is copied.
     *
     * Lists directories from the task's output; falls back to the published
     * copy when there is no source (older Nextflow) or it is gone (publishDir
     * mode 'move').
     */
    boolean addOverlay(QuiltPathify pathify, Path destination, Path source) {
        Path from = (source != null && Files.exists(source)) ? source : destination
        log.debug("addOverlay: $from -> $pathify")
        if (pathify.addOverlayEntries(from)) {
            return true
        }
        log.error("addOverlay: could not add $destination to $pathify")
        recordFailedCopy(pathify.pkgKey())
        return false
    }

    void recordFailedCopy(String key) {
        lock.lock()
        try {
            failedCopies[key] = (failedCopies[key] ?: 0) + 1
        } finally {
            lock.unlock()
        }
    }

    int countFailedCopies(String key) {
        return failedCopies[key] ?: 0
    }

    /**
     * Don't push a package that is missing outputs: a partial package with a
     * SUCCESS message is worse than none.
     */
    boolean shouldPublish(String key) {
        int failed = countFailedCopies(key)
        if (failed > 0) {
            log.error("not publishing ${key}: ${failed} published file(s) could not be added to the package")
            print("\nNOT PUBLISHED: ${key} is missing ${failed} output(s); see errors above\n")
            return false
        }
        if (failureUnrecorded) {
            log.error("not publishing ${key}: a published file failed and could not be recorded")
            print("\nNOT PUBLISHED: ${key} may be missing output(s); see errors above\n")
            return false
        }
        int unknown = countFailedCopies(UNKNOWN_PACKAGE)
        if (unknown > 0) {
            log.error("not publishing ${key}: ${unknown} published file(s) failed before their package was known")
            print("\nNOT PUBLISHED: ${key} may be missing ${unknown} output(s); see errors above\n")
            return false
        }
        return true
    }

    @Override
    void onFlowComplete() {
        try {
            log.debug("onFlowComplete.publishedPaths[${publishedPaths.size()}]: $publishedPaths")
            // create a QuiltProduct for each unique package key
            publishedPaths.each { key, path ->
                log.debug("onFlowComplete: $key -> $path")
                publishPackage(key, path)
            }
        } catch (Throwable e) {
            reportError('onFlowComplete: could not publish packages', e)
        }
    }

    // One package's failure doesn't stop the others
    void publishPackage(String key, QuiltPathify pathify) {
        try {
            if (shouldPublish(key)) {
                makeProduct(pathify)
            }
        } catch (Throwable e) {
            // Even building the message can fail (e.g. out of memory); keep going to the next package
            try {
                reportError("onFlowComplete: could not publish ${key}", e)
                print("\nNOT PUBLISHED: ${key}: ${e}; see log for details\n")
            } catch (Throwable ignored) {
                // nothing left to do safely
            }
        }
    }

    protected QuiltProduct makeProduct(QuiltPathify pathify) {
        return new QuiltProduct(pathify, session)
    }

}
