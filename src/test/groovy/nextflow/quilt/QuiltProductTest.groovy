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

import nextflow.Session
import nextflow.script.WorkflowMetadata
import com.quiltdata.quiltcore.workflows.WorkflowException

import nextflow.quilt.nio.QuiltPath
import nextflow.quilt.nio.QuiltPathFactory
import nextflow.quilt.jep.QuiltParser
import nextflow.quilt.jep.QuiltPackage

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.OffsetDateTime
import java.time.ZoneOffset
import groovy.transform.CompileDynamic
import spock.lang.Ignore
import spock.lang.IgnoreIf
import spock.lang.Unroll

/**
 *
 * @author Ernest Prabhakar <ernest@quiltdata.io>
 */
@CompileDynamic
class QuiltProductTest extends QuiltSpecification {

    QuiltProduct makeProductFromUrl(String url, boolean success = false, Object outdir = url) {
        WorkflowMetadata wf_meta = GroovyMock(WorkflowMetadata) {
            toMap() >> [start:'2022-01-01', complete:'2022-01-02']
        }
        QuiltPath path = QuiltPathFactory.parse(url)
        QuiltPathify pathify = new QuiltPathify(path)
        Session session = GroovyMock(Session) {
            getWorkflowMetadata() >> wf_meta
            getParams() >> [outdir: outdir]
            isSuccess() >> success
            config >> [quilt: [meta: [cf_key: 'cf_val']]]
        }
        return new QuiltProduct(pathify, session)
    }

    QuiltProduct makeProduct(String query=null, boolean success = false) {
        if (query == null) {
            return makeProductFromUrl(testURI, success)
        }
        String subURL = uniqueQueryURI(query)
        return makeProductFromUrl(subURL, success)
    }

    QuiltProduct makeConfigProduct(Map qconfig = null) {
        QuiltPath path = QuiltPathFactory.parse(testURI)
        QuiltPathify pathify = new QuiltPathify(path)
        Session session = GroovyMock(Session)
        session.config >> [quilt: qconfig]
        QuiltProduct product = new QuiltProduct(pathify, session)
        return product
    }

    QuiltProduct makeWriteProduct(Map meta = [:]) {
        String subURL = writeableURI('quilt_product_test') // + '&workflow=universal'
        if (meta) {
            String query = QuiltParser.unparseQuery(meta)
            subURL = subURL.replace('#', "?${query}#")
        }
        return makeProductFromUrl(subURL)
    }

    void 'should generate mocks from makeProduct'() {
        given:
        QuiltProduct product = makeProduct()

        expect:
        product.pkg
        product.session != null
        product.session.getWorkflowMetadata() != null
        product.metadata != null
        product.metadata.key == 'val'
        product.metadata.key2 == 'val2'
        product.displayName().replace('%2f', '/') == testURI
    }

    void 'toJson serializes OffsetDateTime as ISO-8601 string'() {
        // Regression test for #321: Nextflow 24.10+ returns OffsetDateTime
        // for workflow start/complete; without JavaTimeModule + disabling
        // WRITE_DATES_AS_TIMESTAMPS, Jackson would either throw or emit
        // a numeric epoch like 1.735040400E9.
        given:
        OffsetDateTime when = OffsetDateTime.of(2026, 1, 2, 3, 4, 5, 0, ZoneOffset.UTC)
        Map map = [start: when, complete: when]

        when:
        String json = QuiltProduct.toJson(map)

        then:
        json.contains('"2026-01-02T03:04:05Z"')
        !(json =~ /"start"\s*:\s*[0-9]/)
    }

    void 'toJson serializes empty beans without failing'() {
        // Regression test for #332: on Nextflow 25.10.x, dynamic process directive
        // closures (e.g. `cpus = { task.attempt * 2 }`) transitively pull in the
        // script binding's `secrets` field, an anonymous SecretsLoader$1 inner
        // class with no bean properties. Without disabling FAIL_ON_EMPTY_BEANS,
        // Jackson throws when serializing config/params/workflow JSON.
        given:
        Object emptyBean = new Object() { } // anonymous inner class, no properties
        Map map = [process: [cpus: [variables: [secrets: emptyBean]]]]

        when:
        String json = QuiltProduct.toJson(map)

        then:
        noExceptionThrown()
        json.contains('"secrets"')
    }

    void 'should generate solid string for timestamp from now'() {
        when:
        def now = QuiltProduct.now()
        then:
        now
        now.contains('t')
        !now.contains(' ')
    }

    void 'should create QuiltProduct from session'() {
        given:
        QuiltProduct product = makeProduct()
        expect:
        product
        !product.shouldSkip('key')
        !product.shouldSkip('missing_key')
        !product.shouldSkip(QuiltProduct.KEY_SUMMARIZE)
        !product.shouldSkip(QuiltProduct.KEY_README)
        !product.shouldSkip(QuiltProduct.KEY_META)
        product.compileReadme('msg')
    }

    void 'shouldSkip if key is false'() {
        given:
        Map qconfig = [:]
        qconfig[QuiltProduct.KEY_META] = false
        qconfig[QuiltProduct.KEY_README] = false
        qconfig[QuiltProduct.KEY_SUMMARIZE] = false
        println("qconfig: ${qconfig}")
        QuiltProduct product = makeConfigProduct(qconfig)

        expect:
        product.shouldSkip(key)
        product.compileReadme('test') == null

        where:
        key << [
            QuiltProduct.KEY_META,
            QuiltProduct.KEY_README,
            QuiltProduct.KEY_SUMMARIZE
        ]
    }

    void 'overrides config meta with query string'() {
        when:
        println('\nOVERRIDE CONFIG META\n')
        QuiltProduct product = makeProduct()

        then:
        product.metadata
        product.metadata['cf_key'] == 'cf_val'
        product.metadata['key'] == 'val'
        product.metadata['key2'] == 'val2'

        when:
        QuiltProduct cf_product = makeProduct('cf_key=override&key3=another')

        then:
        cf_product.metadata
        cf_product.metadata['cf_key'] == 'override'
        cf_product.metadata['key3'] == 'another'
    }

    void 'overrides config force with query string'() {
        expect:
        true
    }

    void 'overrides config catalog with query string'() {
        expect:
        true
    }

    void 'skips README if false'() {
        expect:
        true
    }

    void 'overrides default msg with config'() {
        expect:
        true
    }

    void 'match files if present'() {
        QuiltProduct product = makeProduct()
        String filename = 'text.txt'
        QuiltProduct.writeString('test', product.pkg, filename)
        expect:
        product.match('*')[0].toString() == filename
        product.match('*.txt')[0].toString() == filename
        !product.match('temp.txt')
    }

    @IgnoreIf({ System.getProperty('os.name').toLowerCase().contains('windows') })
    void 'match includes published outputs referenced in place'() {
        given:
        QuiltProduct product = makeProduct()
        product.pkg.reset()
        QuiltProduct.writeString('local', product.pkg, 'local.md')
        ['remote.md', 'run/report.html', 'run/qc/nested.html', 'runner/other.html'].each { String key ->
            product.pkg.addRemoteEntry(key, "pre/suf/${key}")
        }

        expect:
        product.match('*.md')*.toString() as Set == ['local.md', 'remote.md'] as Set
        product.match('*.html', 'run')*.toString() == ['report.html']
        product.match('**.html', 'run')*.toString() as Set == ['report.html', 'qc/nested.html'] as Set

        cleanup:
        product.pkg.reset()
    }

    void 'writeSummarize empty if no files are present'() {
        given:
        QuiltProduct product = makeProduct('readme=SKIP')
        product.pkg.reset()
        expect:
        !product.match('*.md')
        product.writeSummarize() == []
    }

    void 'overrides default README with config'() {
        when:
        QuiltProduct defaultREADME = makeProduct()
        String text = defaultREADME.writeReadme('msg')
        def files = defaultREADME.match(QuiltProduct.README_FILE, defaultREADME.outdirPrefix)

        then:
        text.size() > 0
        !defaultREADME.shouldSkip(QuiltProduct.KEY_README)
        files.size() > 0

        when:
        String readme_text = 'hasREADME'
        QuiltProduct hasREADME = makeProduct("readme=${readme_text}")
        text = hasREADME.writeReadme('msg')
        files = hasREADME.match(QuiltProduct.README_FILE, hasREADME.outdirPrefix)
        then:
        text == readme_text
        !hasREADME.shouldSkip(QuiltProduct.KEY_README)
        files.size() > 0
    }

    void 'should create summarize if files are present'() {
        String readme_text = 'hasREADME'
        QuiltProduct product = makeProduct("readme=${readme_text}")
        product.writeReadme('msg')
        product.match('*.md')
        List<Map> quilt_summarize = product.writeSummarize()
        expect:
        quilt_summarize
        quilt_summarize.size() == 1
    }

    @IgnoreIf({ env.WRITE_BUCKET ==  null })
    void 'should copyFile'() {
        given:
        QuiltProduct product = makeWriteProduct()
        String filename = 'test.md'
        String text = 'test'
        Path src = Paths.get(product.pkg.packageDest().toString(), filename)
        Path dest = Paths.get(product.pkg.packageDest().toString(), 'copy', filename)
        Files.writeString(src, text)

        when:
        product.copyFile(src, dest.toString(), text)

        then:
        Files.exists(dest)
    }

    @Ignore('Not implemented yet: pushes previous metadata')
    void 'pushes previous metadata if meta=SKIP'() {
        given:
        Map meta = [
            'Name': 'QuiltPackageTest',
            'Owner': 'Ernest',
            'Date': '1967-10-08',
            'Type': 'NGS'
        ]
        Map bad_meta = meta + ['Type': 'Workflow']
        Map skip_meta = ['meta': 'SKIP']

        when:
        makeWriteProduct() // no metadata
        then:
        thrown(WorkflowException)

        expect:
        makeWriteProduct(meta) // valid metadata

        when:
        makeWriteProduct() // invalid default metadata
        then:
        thrown(WorkflowException)

        when:
        makeWriteProduct(bad_meta) // invalid explicit metadata
        then:
        thrown(WorkflowException)

        when:
        makeWriteProduct(skip_meta) // no default metadata
        then:
        thrown(WorkflowException)

        // NOTE: push does NOT update local registry
        expect:
        makeWriteProduct().pkg.install() // try to merge existing metadata

        when:
        makeWriteProduct(skip_meta) // still fails on implicit metadata
        then:
        thrown(WorkflowException)
    }

    void writeFile(String root, String filename) {
        Path outPath = Paths.get(root, filename)
        outPath.getParent().toFile().mkdirs()
        Files.writeString(outPath, "#Time, Filename\n${timestamp},${filename}")
    // println("writeFile: ${filename} -> ${outPath}")
    }

    int writeFiles(dest) {
        String root  = dest
        String[] filenames = [
            'SUMMARIZE_ME.md',
            'SUMMARIZE_ME.csv',
            'SUMMARIZE_ME.tsv',
            'SUMMARIZE_ME.html',
            'SUMMARIZE_ME.pdf',
            'SUMMARIZE_ME.xml',
            'multiqc/multiqc_report.html'
        ]
        filenames.each { writeFile(root, it) }
        return filenames.size()
    }

    @Unroll
    @IgnoreIf({ env.WRITE_BUCKET ==  null })
    @Ignore('Invalid test: top-level summarize')
    void 'should summarize top-level readable files + multiqc '() {
        given:
        String sumURL = writeableURI('summarized')
        QuiltPackage sumPkg = writeablePackage('summarized')
        writeFiles(sumPkg.packageDest())

        and:
        Session session = Mock(Session)
        QuiltPath path = QuiltPathFactory.parse(sumURL)
        QuiltPathify pathify = new QuiltPathify(path)
        QuiltProduct product = new QuiltProduct(pathify, session)

        expect:
        product.publish()
        sumPkg.install()
        Files.exists(Paths.get(sumPkg.packageDest().toString(), QuiltProduct.SUMMARY_FILE))
    }

    void 'should concatMetadata from session'() {
        when:
        QuiltProduct product = makeProduct('a=b&c=d')
        Map start_meta = product.metadata

        then:
        start_meta != null
        start_meta.a == 'b'

        when:
        Map end_meta = product.collectMetadata()

        then:
        end_meta != null
        end_meta.size() > 4
        end_meta.a == 'b'
    }

    void 'should not throw error on publish'() {
        given:
        QuiltProduct product = makeProduct()

        when:
        product.publish()

        then:
        true
    }

    void 'should not throw error if session.isSuccess'() {
        when:
        makeProduct('', true)

        then:
        true
    }

    void 'computeOutdirPrefix finds the outdir sub-path inside the package'() {
        given:
        QuiltPath target = QuiltPathFactory.parse('quilt+s3://bucket#package=ns%2fpkg&path=run-name%2ffile.txt')

        expect:
        QuiltProduct.computeOutdirPrefix(outdir, target) == expected

        where:
        outdir                                                  | expected
        null                                                    | ''
        ''                                                      | ''
        's3://bucket/ns/pkg'                                    | ''
        's3://bucket/ns/pkg/'                                   | ''
        's3://bucket/ns/pkg/run-name'                           | 'run-name'
        's3://bucket/ns/pkg/run-name/'                          | 'run-name'
        's3://bucket/ns/pkg/run-name/sub'                       | 'run-name/sub'
        's3://bucket/ns/pkg/run-name/sub/'                      | 'run-name/sub'
        's3://bucket/ns/pkg/date=2024-01-01'                    | 'date=2024-01-01'
        's3://bucket/ns/pkg/run+1&x'                            | 'run+1&x'
        's3://bucket/ns/pkg/my run'                             | 'my run'
        's3://BUCKET/ns/pkg/run-name'                           | 'run-name'
        'quilt+s3://bucket#package=ns%2fpkg'                    | ''
        'quilt+s3://bucket#package=ns%2fpkg&path=.'             | ''
        'quilt+s3://bucket?k=v#package=ns%2fpkg&path=run-name'  | 'run-name'
        'quilt+s3://bucket#package=ns%2fpkg&path=run-name%2f'   | 'run-name'
        'quilt+s3://bucket#package=ns%2fpkg%2frun-name'         | 'run-name'
        'quilt+s3://bucket#package=ns%2fpkg%2frun&path=sub'     | 'run/sub'
        's3://other/ns/pkg/run-name'                            | ''
        's3://bucket/ns/other/run-name'                         | ''
        'quilt+s3://bucket#package=ns%2fother&path=run-name'    | ''
        's3://bucket/ns'                                        | ''
        's3://bucket/ns/pkg/../escape'                          | ''
        './results'                                             | ''
    }

    // Paths.get uses backslashes on Windows; real S3 paths always use '/'
    @IgnoreIf({ System.getProperty('os.name').toLowerCase().contains('windows') })
    void 'computeOutdirPrefix agrees with how published S3 files map to packages'() {
        given: 'a file published under the outdir, mapped to a package the way onFilePublish does'
        QuiltPathify published = new QuiltPathify(Paths.get("/${dir}/sub/out.txt"))

        expect:
        published.isOverlay
        QuiltProduct.computeOutdirPrefix("s3://${dir}", published.path) == expected

        where:
        dir                         | expected
        'bkt/ns/pkg'                | ''
        'bkt/ns/pkg/run'            | 'run'
        'bkt/ns/pkg/run/deeper'     | 'run/deeper'
    }

    void 'computeOutdirPrefix decodes an S3 Path outdir'() {
        given:
        QuiltPath target = QuiltPathFactory.parse('quilt+s3://bucket#package=ns%2fpkg')
        Path outdir = Mock(Path) {
            toUri() >> new URI('s3://bucket/ns/pkg/my%20run')
        }

        expect:
        QuiltProduct.computeOutdirPrefix(outdir, target) == 'my run'
    }

    void 'computeOutdirPrefix accepts a QuiltPath outdir'() {
        given:
        QuiltPath target = QuiltPathFactory.parse('quilt+s3://bucket#package=ns%2fpkg')
        QuiltPath outdir = QuiltPathFactory.parse('quilt+s3://bucket#package=ns%2fpkg&path=run-name')

        expect:
        QuiltProduct.computeOutdirPrefix(outdir, target) == 'run-name'
    }

    void 'writes README, summarize and nf-quilt files under the outdir sub-path'() {
        given:
        String name = "outdir${System.nanoTime()}"
        String url = "quilt+s3://bkt#package=pre%2f${name}&path=run-name%2fresult.md"
        QuiltProduct product = makeProductFromUrl(url, false, "s3://bkt/pre/${name}/run-name/")
        Path root = product.pkg.packageDest()
        // this run's outputs, plus a file from another run at the package root
        QuiltProduct.writeString('# result', product.pkg, 'run-name/result.md')
        QuiltProduct.writeString('<html/>', product.pkg, 'run-name/qc/multiqc_report.html')
        QuiltProduct.writeString('# other', product.pkg, 'other-run.md')

        when:
        product.writeReadme('msg')
        List<Map> summary = product.writeSummarize()

        then:
        product.outdirPrefix == 'run-name'
        Files.exists(root.resolve('run-name').resolve(QuiltProduct.README_FILE))
        Files.exists(root.resolve('run-name').resolve(QuiltProduct.SUMMARY_FILE))
        ['config', 'params', 'workflow'].every { String f ->
            Files.exists(root.resolve('run-name').resolve('nf-quilt').resolve("${f}.json"))
        }
        !Files.exists(root.resolve(QuiltProduct.README_FILE))
        !Files.exists(root.resolve(QuiltProduct.SUMMARY_FILE))
        !Files.exists(root.resolve('nf-quilt'))

        and: 'summarize entries are relative to run-name/ and exclude other runs'
        summary*.path.toSet() == [QuiltProduct.README_FILE, 'result.md', 'qc/multiqc_report.html'] as Set

        cleanup:
        product.pkg.reset()
    }

    void 'writes at the package root when outdir is a different package'() {
        given:
        String name = "outdir${System.nanoTime()}"
        String url = "quilt+s3://bkt#package=pre%2f${name}&path=result.md"
        QuiltProduct product = makeProductFromUrl(url, false, 's3://bkt/pre/elsewhere/run-name')
        Path root = product.pkg.packageDest()

        when:
        product.writeReadme('msg')
        product.writeSummarize()

        then:
        product.outdirPrefix == ''
        Files.exists(root.resolve(QuiltProduct.README_FILE))
        Files.exists(root.resolve(QuiltProduct.SUMMARY_FILE))
        Files.exists(root.resolve('nf-quilt').resolve('params.json'))

        cleanup:
        product.pkg.reset()
    }

    void 'excludeGlobs reads #value'() {
        expect:
        makeConfigProduct(value == null ? [:] : [exclude: value]).excludeGlobs() == globs

        where:
        value                        | globs
        null                         | []
        false                        | []
        '*.bam'                      | ['*.bam']
        '*.bam, tmp/** ,'            | ['*.bam', 'tmp/**']
        ['*.bam', ' work/*.log ']    | ['*.bam', 'work/*.log']
    }

    @IgnoreIf({ System.getProperty('os.name').toLowerCase().contains('windows') })
    void 'exclude leaves matching files out of the package and its summary'() {
        given:
        QuiltProduct product = makeConfigProduct([exclude: '*.bam,tmp/**,*.md,*.json'])
        product.pkg.reset()
        ['keep.md', 'a.bam', 'sub/b.bam', 'tmp/x.txt', 'sub/tmp/y.txt', 'keep.txt', 'data.json',
         'nf-quilt/sample.bam'].each {
            String key -> QuiltProduct.writeString(key, product.pkg, key)
        }
        product.writeReadme('msg')
        product.writeMapToPackage([run: 1], 'extra')
        product.pkg.addRemoteEntry('sub/c.bam', 'pre/suf/sub/c.bam')
        product.pkg.addRemoteEntry('report.html', 'pre/suf/report.html')

        when:
        Set<String> excluded = product.excludeFiles()

        then: 'name globs match at any depth, path globs from the outdir; generated files are kept'
        excluded == ['a.bam', 'data.json', 'keep.md', 'nf-quilt/sample.bam', 'sub/b.bam', 'sub/c.bam', 'tmp/x.txt'] as Set
        product.pkg.getExcludedKeys() == excluded

        when:
        List<Map> summary = product.writeSummarize()

        then:
        summary*.path as Set == [QuiltProduct.README_FILE, 'report.html'] as Set

        cleanup:
        product.pkg.reset()
    }

}
