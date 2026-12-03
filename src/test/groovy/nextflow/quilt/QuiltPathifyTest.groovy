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

import nextflow.quilt.jep.QuiltPackage
import nextflow.quilt.jep.QuiltPackage.RemoteEntry
import nextflow.quilt.jep.QuiltParser
import nextflow.quilt.nio.QuiltPath
import nextflow.quilt.nio.QuiltPathFactory

import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.Path
import spock.lang.IgnoreIf
import groovy.transform.CompileDynamic

/**
 * Test class for QuiltPathify
 *
 * Author: Ernest Prabhakar <ernest@quiltdata.io>
 */

@CompileDynamic
class QuiltPathifyTest extends QuiltSpecification {

    final static private String DP = 'default_prefix'
    final static private String DS = 'default_suffix'
    final static private String DB = QuiltParser.NULL_BUCKET

    QuiltPathify getPathify(String uri = SpecURI()) {
        QuiltPath path = QuiltPathFactory.parse(uri)
        QuiltPathify pathify = new QuiltPathify(path)
        return pathify
    }

    void 'test uriFromS3File'() {
        expect:
        def quilt_uri = QuiltPathify.uriFromS3File(s3path)
        quilt_uri == expected

        where:
        s3path                      | expected
        '/bkt/pre/suf/fold/FILE.md' | 'quilt+s3://bkt#package=pre%2fsuf&path=fold/FILE.md'
        '/bkt/pre/suf/FILE.md'      | 'quilt+s3://bkt#package=pre%2fsuf&path=FILE.md'
        '/bkt/pre/FILE.md'          | "quilt+s3://bkt#package=pre%2f${DS}&path=FILE.md"
        '/bkt/FILE.md'              | "quilt+s3://bkt#package=${DP}%2f${DS}&path=FILE.md"
        '/FILE.md'                  | "quilt+s3://${DB}#package=${DP}%2f${DS}&path=FILE.md"
    }

    void 'test with QuiltPath'() {
        when:
        String uri = SpecURI()
        QuiltPath path = QuiltPathFactory.parse(uri)
        QuiltPathify pathify = new QuiltPathify(path)

        then:
        pathify.isOverlay == false
        pathify.uri == uri
        pathify.path == path
        getPathify().uri == uri
    }

    void 'test findQuiltPath returns boolean'() {
        when:
        QuiltPathify pathify = getPathify()

        then:
        rc == pathify.findQuiltPath(path)

        where:
        rc    | path
        false | 'FILE.md'
        true  | 'bucket#package=prefix%2fsuffix&path=FILE.md'
        true  | 'bkt#package=pre%2fsuffix&path=inputs%2fbkt#package=pre%2fsuffix@af541d2%2fdata.tsv'
    }

    void 'test findQuiltPath overrides attributes'() {
        when:
        QuiltPathify pathify = getPathify()
        pathify.findQuiltPath('buck#package=prefix%2fsuffix&path=.%2fFILE.md')

        then:
        pathify.isOverlay == false
        pathify.uri == 'quilt+s3://buck#package=prefix%2fsuffix&path=.%2fFILE.md'
        pathify.path.toString() == 'buck#package=prefix%2fsuffix&path=.%2fFILE.md'
        pathify.pkg.toUriString() == 'quilt+s3://buck#package=prefix%2fsuffix&path=.%2fFILE.md'
    }

    void 'test findQuiltPath preserves metadata'() {
        when:
        String now = QuiltProduct.now()
        String meta = "meta=${now}"
        String uriWith = uniqueQueryURI(meta)
        String uriWithout = uriWith.replace("?$meta", '')
        QuiltPathify pathify1 = getPathify(uriWith)

        then:
        uriWith.contains(meta)
        pathify1.uri == uriWith
        pathify1.pkg.toUriString() == uriWith

        when:
        QuiltPathify pathify2 = getPathify(uriWithout)

        then:
        pathify2.pkgKey() == pathify1.pkgKey()
        pathify2.uri == uriWithout
        pathify2.pkg.toUriString() == uriWith
    }

    // TODO: Test findQuiltPath works for dynamic URIs

    void 'test makeQuiltPath'() {
        when:
        QuiltPathify pathify = getPathify()
        pathify.makeQuiltPath(s3File)

        then:
        pathify.isOverlay == false
        pathify.uri == "quilt+s3://${uri}"
        pathify.path.toString() == uri
        pathify.pkg.toUriString() == "quilt+s3://${uri}"

        where:
        s3File                      | uri
        '/bkt/pre/suf/fold/FILE.md' | 'bkt#package=pre%2fsuf&path=fold%2fFILE.md'
    }

    @IgnoreIf({ System.getProperty('os.name').toLowerCase().contains('windows') })
    void 'addOverlayEntries records a published file at its package sub-path'() {
        given:
        // Publish destination: bucket/ns/name come from the first three segments
        QuiltPathify pathify = new QuiltPathify(Paths.get("/bkt/pre/suf/${sub_path}"))
        pathify.pkg.reset()
        Path tempFolder = Files.createTempDirectory('src')
        Path source = tempFolder.resolve('source.md')
        Files.writeString(source, 'hello')

        when:
        boolean added = pathify.addOverlayEntries(source)

        then: 'nothing is copied; the package references the published object'
        pathify.isOverlay
        pathify.path.sub_paths() == sub_path
        added
        pathify.pkg.getRemoteEntries() == [(sub_path): new RemoteEntry("pre/suf/${sub_path}", source.toAbsolutePath())]
        !Files.exists(pathify.pkg.packageDest().resolve(sub_path))

        cleanup:
        pathify.pkg.reset()
        QuiltPackage.deleteDirectory(tempFolder)

        where:
        sub_path << ['FILE.md', 'a_folder/FILE.md', 'a/b/FILE.md']
    }

    void 'normalizedKey: #subPath -> #key'() {
        expect:
        QuiltPathify.normalizedKey(subPath) == key

        where:
        subPath                     | key
        'FILE.md'                   | 'FILE.md'
        'a//b/./FILE.md'            | 'a/b/FILE.md'
        'missing_dir/../NORM.md'    | 'NORM.md'
        '../../escape/FILE.md'      | null
        'a/../../FILE.md'           | null
        'a/..'                      | null
        ''                          | null
        null                        | null
    }

    @IgnoreIf({ System.getProperty('os.name').toLowerCase().contains('windows') })
    void 'addOverlayEntries records the normalized sub-path'() {
        given:
        QuiltPathify pathify = new QuiltPathify(Paths.get('/bkt/pre/suf/missing_dir/../NORM.md'))
        pathify.pkg.reset()

        expect:
        pathify.addOverlayEntries(Paths.get('/nonexistent/NORM.md'))
        pathify.pkg.getRemoteEntries().keySet() == ['NORM.md'] as Set

        cleanup:
        pathify.pkg.reset()
    }

    @IgnoreIf({ System.getProperty('os.name').toLowerCase().contains('windows') })
    void 'addOverlayEntries refuses sub-paths that escape the package'() {
        given:
        QuiltPathify pathify = new QuiltPathify(Paths.get('/bkt/pre/suf/../../escape/FILE.md'))
        pathify.pkg.reset()

        expect:
        !pathify.addOverlayEntries(Paths.get('/nonexistent/FILE.md'))
        pathify.pkg.getRemoteEntries().isEmpty()
    }

    @IgnoreIf({ System.getProperty('os.name').toLowerCase().contains('windows') })
    void 'addOverlayEntries records every file in a published directory'() {
        given:
        QuiltPathify pathify = new QuiltPathify(Paths.get('/bkt/pre/suf/run/reports'))
        pathify.pkg.reset()
        Path source = Files.createTempDirectory('reports')
        Files.createDirectories(source.resolve('qc'))
        Files.writeString(source.resolve('summary.html'), 'top')
        Files.writeString(source.resolve('qc').resolve('multiqc_report.html'), 'nested')

        when:
        boolean added = pathify.addOverlayEntries(source)

        then:
        added
        pathify.pkg.getRemoteEntries() == [
            'run/reports/qc/multiqc_report.html': new RemoteEntry('pre/suf/run/reports/qc/multiqc_report.html',
                source.resolve('qc/multiqc_report.html').toAbsolutePath()),
            'run/reports/summary.html': new RemoteEntry('pre/suf/run/reports/summary.html',
                source.resolve('summary.html').toAbsolutePath()),
        ]

        cleanup:
        pathify.pkg.reset()
        QuiltPackage.deleteDirectory(source)
    }

    @IgnoreIf({ System.getProperty('os.name').toLowerCase().contains('windows') })
    void 'overlay sub-paths keep special characters: #name'() {
        expect:
        new QuiltPathify(Paths.get("/bkt/pre/suf/run/${name}")).path.sub_paths() == "run/${name}"

        where:
        name << ['plain.txt', 'ctrl+treated.bam', 'a&b.txt', '50%.txt', 'my file.txt', 'k=v.txt', 'x#y.txt']
    }

    @IgnoreIf({ System.getProperty('os.name').toLowerCase().contains('windows') })
    void 'addOverlayEntries follows a symlinked output directory'() {
        given: 'a work-dir output that is a link to a staged folder'
        QuiltPathify pathify = new QuiltPathify(Paths.get('/bkt/pre/suf/run/staged'))
        pathify.pkg.reset()
        Path work = Files.createTempDirectory('work')
        Path real = Files.createDirectories(work.resolve('real/sub'))
        Files.writeString(real.resolve('data.txt'), 'linked')
        Path link = Files.createSymbolicLink(work.resolve('staged'), work.resolve('real'))

        when:
        boolean added = pathify.addOverlayEntries(link)

        then:
        added
        pathify.pkg.getRemoteEntries().keySet() == ['run/staged/sub/data.txt'] as Set

        cleanup:
        pathify.pkg.reset()
        QuiltPackage.deleteDirectory(work)
    }

    @IgnoreIf({ System.getProperty('os.name').toLowerCase().contains('windows') })
    void 'addOverlayEntries uses the real S3 key when the outdir is shallow'() {
        given: 'a directory published to s3://bkt/results/fastqc (package results/default_suffix)'
        QuiltPathify pathify = new QuiltPathify(Paths.get('/bkt/results/fastqc'))
        pathify.pkg.reset()
        Path source = Files.createTempDirectory('fastqc')
        Files.writeString(source.resolve('a.html'), 'report')

        expect:
        pathify.pkg.packageName == "results/${DS}"
        pathify.addOverlayEntries(source)
        pathify.pkg.getRemoteEntries() == [
            'fastqc/a.html': new RemoteEntry('results/fastqc/a.html', source.resolve('a.html').toAbsolutePath()),
        ]

        cleanup:
        pathify.pkg.reset()
        QuiltPackage.deleteDirectory(source)
    }

    void 's3KeyFromPath: #s3path -> #key'() {
        expect:
        QuiltPathify.s3KeyFromPath(s3path) == key

        where:
        s3path                          | key
        '/bkt/pre/suf/run/FILE.md'      | 'pre/suf/run/FILE.md'
        '/bkt/results/fastqc'           | 'results/fastqc'
        '/bkt/pre/suf/a/../FILE.md'     | 'pre/suf/FILE.md'
        '/bkt/../escape'                | null
        '/bkt'                          | null
    }

    void 'addOverlayEntries ignores non-overlay paths'() {
        expect:
        !new QuiltPathify(QuiltPathFactory.parse('quilt+s3://bkt#package=pre%2fsuf&path=FILE.md'))
            .addOverlayEntries(Paths.get('unused'))
    }

    void 'localCopy only keeps files on local disk'() {
        expect:
        QuiltPathify.localCopy(Paths.get('/tmp/x.txt')) == Paths.get('/tmp/x.txt').toAbsolutePath()
        QuiltPathify.localCopy(QuiltPathFactory.parse('quilt+s3://bkt#package=pre%2fsuf&path=x.txt')) == null
    }

    void 'isPackageable only accepts S3 and Quilt destinations'() {
        expect: 'quilt+s3, s3 and local package-named paths are packaged'
        QuiltPathify.isPackageable(QuiltPathFactory.parse('quilt+s3://bkt#package=pre%2fsuf&path=a'))
        QuiltPathify.isPackageable(s3Path('/bkt/pre/suf/run/a.txt'))
        QuiltPathify.isPackageable(Paths.get('/tmp/quilt+s3:/bkt#package=pre%2fsuf'))

        and: 'local outdirs are not'
        !QuiltPathify.isPackageable(Paths.get('/mnt/runners/work/output/a.txt'))
        !QuiltPathify.isPackageable(Paths.get('output/a.txt'))
    }

}
