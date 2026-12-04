/* groovylint-disable MethodName */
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

import nextflow.quilt.nio.QuiltPath
import nextflow.quilt.nio.QuiltPathFactory
import nextflow.Session
import spock.lang.IgnoreIf
import java.nio.file.Files
import nextflow.quilt.jep.QuiltPackage
import nextflow.quilt.jep.QuiltPackage.RemoteEntry
//import spock.lang.Ignore

import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicInteger
import java.nio.file.Path
import groovy.transform.CompileDynamic

/**
 *
 * @author Ernest Prabhakar <ernest@quiltdata.io>
 */
@CompileDynamic
class QuiltObserverTest extends QuiltSpecification {

    Session mockSession(boolean success = false) {
        String quilt_uri = 'quilt+s3://bucket#package=prefix%2fsuffix'
        return GroovyMock(Session) {
            getParams() >> [pubNot: 'foo', pubBad: 'foo:bar', outdir: SpecURI(), pubDir: testURI, inDir: quilt_uri]
            isSuccess() >> success
            config >> [quilt: [metadata: [key: 'value']]]
            workDir >> Paths.get('./work')
        }
    }
    QuiltObserver makeObserver(boolean success = false) {
        QuiltObserver observer = new QuiltObserver()
        observer.onFlowCreate(mockSession(success))
        return observer
    }

    void 'should not error on onFlowComplete success'() {
        given:
        String quilt_uri = 'quilt+s3://bucket#package=prefix%2fsuffix'
        QuiltObserver observer = makeObserver()
        QuiltPath badPath = QuiltPathFactory.parse(quilt_uri)
        when:
        observer.onFlowCreate(mockSession(false))
        observer.onFilePublish(badPath)
        observer.onFlowComplete()
        observer.countPublishedPaths() > 0
        then:
        true
    }

    void 'should not add publishedPaths if uninitialized'() {
        given:
        QuiltObserver observer = new QuiltObserver()
        QuiltPath validPath = QuiltPathFactory.parse(SpecURI())

        when:
        // uninitialized
        observer.onFilePublish(validPath, validPath.localPath())
        then:
        validPath.pkg().isBucketAccessible()
        observer.countPublishedPaths() == 0
    }

    void 'should only add publishedPaths if valid path'() {
        given:
        QuiltObserver observer = makeObserver()
        QuiltPath badPath = QuiltPathFactory.parse('quilt+s3://bucket#package=prefix%2fsuffix')
        QuiltPath validPath = QuiltPathFactory.parse(SpecURI())
        Path localPath = Paths.get('/work/bkt/prefix/suffix')

        when:
        // bad path
        observer.onFlowCreate(mockSession(false))
        observer.onFilePublish(badPath, badPath.localPath())
        then:
        observer.countPublishedPaths() == 0

        when:
        // no source
        observer.onFilePublish(badPath, null)
        then:
        observer.countPublishedPaths() == 0

        when:
        // local path (not packaged, and its first segment is not checked as a bucket)
        int checked = observer.countCheckedBuckets()
        observer.onFilePublish(localPath, null)
        then:
        observer.countPublishedPaths() == 0
        observer.countCheckedBuckets() == checked

        when:
        // valid bucket
        observer.onFilePublish(validPath, validPath.localPath())
        observer.onFlowComplete()
        then:
        validPath.pkg().isBucketAccessible()
        observer.countPublishedPaths() == 1
    }

    @IgnoreIf({ System.getProperty('os.name').toLowerCase().contains('windows') })
    void 'addOverlay references a published S3 file from the package'() {
        given: 'a file published to s3://bkt/pre/<pkg>/run/out.txt'
        String name = "overlay${System.nanoTime()}"
        Path destination = Paths.get("/bkt/pre/${name}/run/out.txt")
        QuiltPathify pathify = new QuiltPathify(destination)
        Path workDir = Files.createTempDirectory('work')
        Path source = workDir.resolve('out.txt')
        Files.writeString(source, 'task output')

        expect:
        pathify.isOverlay
        new QuiltObserver().addOverlay(pathify, destination, source)
        pathify.pkg.getRemoteEntries() == ['run/out.txt': new RemoteEntry("pre/${name}/run/out.txt", source.toAbsolutePath())]
        !Files.exists(pathify.pkg.packageDest().resolve('run/out.txt'))

        cleanup:
        pathify.pkg.reset()
        QuiltPackage.deleteDirectory(workDir)
    }

    @IgnoreIf({ System.getProperty('os.name').toLowerCase().contains('windows') })
    void 'addOverlay lists a directory from the published copy when the source is #reason'() {
        given: 'the published directory exists (stand-in for the S3 prefix)'
        Path published = Files.createTempDirectory('s3')
        Path destination = published.resolve("bkt/pre/overlay${System.nanoTime()}/run/reports")
        Files.createDirectories(destination)
        Files.writeString(destination.resolve('a.txt'), 'published')
        QuiltPathify pathify = new QuiltPathify(Paths.get('/' + published.relativize(destination).toString()))

        expect:
        new QuiltObserver().addOverlay(pathify, destination, source)
        pathify.pkg.getRemoteEntries().keySet() == ['run/reports/a.txt'] as Set

        cleanup:
        pathify.pkg.reset()
        QuiltPackage.deleteDirectory(published)

        where:
        reason          | source
        'missing'       | null
        'moved away'    | Paths.get('/nonexistent/work/reports')
    }

    @IgnoreIf({ System.getProperty('os.name').toLowerCase().contains('windows') })
    void 'addOverlay records a failure and blocks publishing that package'() {
        given: 'a published path that cannot be placed inside its package'
        QuiltObserver observer = new QuiltObserver()
        Path destination = Paths.get("/bkt/pre/overlay${System.nanoTime()}/../../escape/out.txt")
        QuiltPathify pathify = new QuiltPathify(destination)
        String key = pathify.pkgKey()

        expect:
        observer.shouldPublish(key)
        !observer.addOverlay(pathify, destination, Paths.get('/nonexistent/out.txt'))
        observer.countFailedCopies(key) == 1
        !observer.shouldPublish(key)
        pathify.pkg.getRemoteEntries().isEmpty()

        cleanup:
        pathify.pkg.reset()
    }

    @IgnoreIf({ env.WRITE_BUCKET == null || System.getProperty('os.name').toLowerCase().contains('windows') })
    void 'onFilePublish adds a file published to an s3 outdir to the package'() {
        given:
        QuiltObserver observer = makeObserver()
        String name = "overlay${System.nanoTime()}"
        Path destination = s3Path("/${writeBucket}/test/${name}/run/out.txt")
        Path source = Files.createTempFile('out', '.txt')
        Files.writeString(source, 'published output')

        when:
        observer.onFilePublish(destination, source)
        QuiltPathify pathify = new QuiltPathify(destination)

        then:
        observer.countPublishedPaths() == 1
        pathify.pkg.getRemoteEntries() == ['run/out.txt': new RemoteEntry("test/${name}/run/out.txt", source.toAbsolutePath())]

        cleanup:
        pathify?.pkg?.reset()
        Files.deleteIfExists(source)
    }

    void 'onFilePublish skips a local outdir without checking a bucket'() {
        given:
        QuiltObserver observer = makeObserver()
        Path destination = Paths.get('/mnt/runners/work/output/fastqc/out.txt')

        when:
        observer.onFilePublish(destination, destination)
        observer.onFilePublish(destination.resolveSibling('other.txt'), null)

        then:
        observer.countCheckedBuckets() == 0
        observer.countPublishedPaths() == 0
    }

    QuiltPathify stubAccess(String p, AtomicInteger checks, Boolean result) {
        return new QuiltPathify(s3Path(p)) {
            @Override
            Boolean bucketAccess() {
                checks.incrementAndGet()
                return result
            }
        }
    }

    void 'isBucketAccessible remembers a definite result for the rest of the run'() {
        given:
        QuiltObserver observer = new QuiltObserver()
        AtomicInteger checks = new AtomicInteger()

        expect:
        !observer.isBucketAccessible(stubAccess('/bad/pre/suf/a.txt', checks, false))
        !observer.isBucketAccessible(stubAccess('/bad/pre/suf/b.txt', checks, true))
        observer.isBucketAccessible(stubAccess('/good/pre/suf/a.txt', checks, true))
        observer.isBucketAccessible(stubAccess('/good/other/pkg/b.txt', checks, false))
        checks.get() == 2
        observer.countCheckedBuckets() == 2
    }

    void 'isBucketAccessible lets a file through when the check is inconclusive, and retries it'() {
        given:
        QuiltObserver observer = new QuiltObserver()
        AtomicInteger checks = new AtomicInteger()

        expect: 'an inconclusive check does not skip the file, and is not remembered'
        observer.isBucketAccessible(stubAccess('/flaky/pre/suf/a.txt', checks, null))
        observer.countCheckedBuckets() == 0

        and: 'the next file checks again, and a definite answer is remembered'
        !observer.isBucketAccessible(stubAccess('/flaky/pre/suf/b.txt', checks, false))
        !observer.isBucketAccessible(stubAccess('/flaky/pre/suf/c.txt', checks, null))
        checks.get() == 2
    }

    void 'isBucketAccessible stops checking after repeated inconclusive checks'() {
        given:
        QuiltObserver observer = new QuiltObserver()
        AtomicInteger checks = new AtomicInteger()

        when:
        (1..QuiltObserver.MAX_BUCKET_CHECKS + 2).each { int i ->
            assert observer.isBucketAccessible(stubAccess("/down/pre/suf/${i}.txt", checks, null))
        }

        then:
        checks.get() == QuiltObserver.MAX_BUCKET_CHECKS
        observer.countCheckedBuckets() == 1
    }

    // Each result is returned by one bucket check; a Throwable is thrown instead
    QuiltObserver scriptedObserver(List<Object> results) {
        Iterator<Object> next = results.iterator()
        QuiltObserver observer = new QuiltObserver() {
            @Override
            protected Boolean checkBucket(QuiltPathify pathify) {
                Object result = next.next()
                if (result instanceof Throwable) {
                    throw (Throwable) result
                }
                return (Boolean) result
            }
        }
        observer.onFlowCreate(mockSession())
        return observer
    }

    void 'onFilePublish keeps #files outputs, push #verdict, when bucket checks return #results'() {
        given: 'outputs published to s3://bkt/pre/<pkg>/run/'
        QuiltObserver observer = scriptedObserver(results)
        String prefix = "/bkt/pre/scripted${System.nanoTime()}/run"
        Path work = Files.createTempDirectory('work')
        List<String> names = (1..results.size()).collect { int i -> "out${i}.txt" }

        when:
        names.each { String name ->
            Path source = work.resolve(name)
            Files.writeString(source, name)
            observer.onFilePublish(s3Path("${prefix}/${name}"), source)
        }
        QuiltPathify pathify = new QuiltPathify(s3Path("${prefix}/out1.txt"))

        then:
        pathify.pkg.getRemoteEntries().size() == files
        observer.shouldPublish(pathify.pkgKey()) == (verdict == 'allowed')

        cleanup:
        pathify?.pkg?.reset()
        QuiltPackage.deleteDirectory(work)

        where:
        results                                 | files | verdict
        [null, true]                            | 2     | 'allowed'  // transient failure, then OK: nothing dropped
        [null, null]                            | 2     | 'allowed'  // never conclusive: push-time HEADs decide
        [new NoSuchElementException('x'), true] | 2     | 'allowed'  // check threw: inconclusive, not dropped
        [false]                                 | 0     | 'blocked'  // refused up front: nothing to push anyway
        [null, false]                           | 1     | 'blocked'  // refused after an output was added
    }

    void 'onFilePublish never throws; an Error blocks only that s3 outdir package'() {
        given: 'a bucket check that throws an Error, which Nextflow would turn into an abort'
        QuiltObserver observer = scriptedObserver([new NoClassDefFoundError('boom'), true])
        String failing = "/bkt/pre/error${System.nanoTime()}/run/out.txt"
        String other = "/bkt2/pre/ok${System.nanoTime()}/run/out.txt"
        Path source = Files.createTempFile('out', '.txt')

        when:
        observer.onFilePublish(s3Path(failing), source)
        observer.onFilePublish(s3Path(other), source)

        then:
        noExceptionThrown()
        !observer.shouldPublish(new QuiltPathify(s3Path(failing)).pkgKey())
        observer.shouldPublish(new QuiltPathify(s3Path(other)).pkgKey())

        cleanup:
        new QuiltPathify(s3Path(failing)).pkg.reset()
        new QuiltPathify(s3Path(other)).pkg.reset()
        Files.deleteIfExists(source)
    }

    void 'onFilePublish blocks every package when an s3 file fails before its package is known'() {
        given:
        QuiltObserver observer = new QuiltObserver() {
            @Override
            protected QuiltPathify makePathify(Path destination) {
                throw new StackOverflowError()
            }
        }
        observer.onFlowCreate(mockSession())

        when:
        observer.onFilePublish(s3Path('/bkt/pre/suf/out.txt'), null)

        then: 'even one first registered from a quilt+s3 outdir, which may also get s3 outputs'
        noExceptionThrown()
        !observer.shouldPublish('bucket#package=quilt%2fpkg')

        when: 'a quilt+s3 file failing before its package is known is already staged'
        QuiltObserver quiltOnly = new QuiltObserver() {
            @Override
            protected QuiltPathify makePathify(Path destination) {
                throw new StackOverflowError()
            }
        }
        quiltOnly.onFlowCreate(mockSession())
        quiltOnly.onFilePublish(QuiltPathFactory.parse(SpecURI()), null)

        then:
        noExceptionThrown()
        quiltOnly.shouldPublish('bucket#package=quilt%2fpkg')
    }

    void 'onFlowComplete never throws, and one failing package does not stop the others'() {
        given:
        List<String> published = []
        QuiltObserver observer = new QuiltObserver() {
            @Override
            protected QuiltProduct makeProduct(QuiltPathify pathify) {
                if (pathify.pkgKey().contains('first')) {
                    throw new OutOfMemoryError('boom')
                }
                published << pathify.pkgKey()
                return null
            }
        }
        observer.onFlowCreate(mockSession(true))
        QuiltPathify first = new QuiltPathify(s3Path('/bkt/pre/first/out.txt'))
        QuiltPathify second = new QuiltPathify(s3Path('/bkt/pre/second/out.txt'))
        observer.addPublishedPath(first.pkgKey(), first)
        observer.addPublishedPath(second.pkgKey(), second)

        when:
        observer.onFlowComplete()

        then:
        noExceptionThrown()
        published == [second.pkgKey()]

        cleanup:
        first.pkg.reset()
        second.pkg.reset()
    }

    void 'onFlowCreate never throws, and disables packaging if it fails'() {
        given:
        Session session = GroovyMock(Session) {
            getConfig() >> { throw new LinkageError('boom') }
        }
        QuiltObserver observer = new QuiltObserver()

        when:
        observer.onFlowCreate(session)
        observer.onFilePublish(s3Path('/bkt/pre/suf/out.txt'), null)

        then:
        noExceptionThrown()
        observer.countPublishedPaths() == 0
    }

    void 'onFilePublish never throws even if recording the failure fails, and pushes nothing'() {
        given:
        QuiltObserver observer = new QuiltObserver() {
            @Override
            protected QuiltPathify makePathify(Path destination) {
                throw new StackOverflowError()
            }

            @Override
            void recordFailedCopy(String key) {
                throw new OutOfMemoryError('again')
            }
        }
        observer.onFlowCreate(mockSession())

        when:
        observer.onFilePublish(s3Path('/bkt/pre/suf/out.txt'), null)

        then:
        noExceptionThrown()
        !observer.shouldPublish('bucket#package=any%2fpkg')
    }

    void 'publishPackage never throws, even if the error cannot be printed'() {
        given: 'an error whose toString fails, as after running out of memory'
        Throwable unprintable = new OutOfMemoryError() {
            @Override
            String toString() {
                throw new OutOfMemoryError('again')
            }

            @Override
            String getMessage() {
                throw new OutOfMemoryError('again')
            }
        }
        QuiltObserver observer = new QuiltObserver() {
            @Override
            protected QuiltProduct makeProduct(QuiltPathify pathify) {
                throw unprintable
            }
        }
        observer.onFlowCreate(mockSession(true))
        QuiltPathify target = new QuiltPathify(s3Path('/bkt/pre/unprintable/out.txt'))

        when:
        observer.publishPackage(target.pkgKey(), target)

        then:
        noExceptionThrown()

        cleanup:
        target.pkg.reset()
    }

}
