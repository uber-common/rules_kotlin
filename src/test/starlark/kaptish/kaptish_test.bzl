# Copyright 2026 The Bazel Authors. All rights reserved.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#    http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

load("@bazel_skylib//lib:unittest.bzl", "analysistest", "asserts")
load("//kotlin/internal:defs.bzl", "KtJvmInfo")

def _kaptish_generated_sources_test_impl(ctx):
    """Verify Kaptish-generated sources are included in KtJvmInfo."""
    env = analysistest.begin(ctx)
    kotlin_info = analysistest.target_under_test(env)[KtJvmInfo]
    kaptish_source_jar = "kaptish_test_lib-java-gensrc.jar"

    output_generated_source_jars = [
        jar.basename
        for output in kotlin_info.outputs.jars
        for jar in output.generated_src_jars
    ]
    asserts.true(
        env,
        kaptish_source_jar in output_generated_source_jars,
        "KtJvmInfo outputs should include Kaptish-generated sources",
    )

    additional_generated_source_jars = [
        jar.basename
        for jar in kotlin_info.additional_generated_source_jars
    ]
    asserts.true(
        env,
        kaptish_source_jar in additional_generated_source_jars,
        "KtJvmInfo should include Kaptish-generated sources",
    )

    return analysistest.end(env)

kaptish_generated_sources_test = analysistest.make(
    _kaptish_generated_sources_test_impl,
    config_settings = {
        "//command_line_option:extra_toolchains": [
            "//src/test/starlark/kaptish:kaptish_toolchain",
        ],
    },
)

def _kaptish_replaces_kapt_test_impl(ctx):
    """Under Kaptish, a Kotlin-only target with annotation processors runs javac, not KAPT."""
    env = analysistest.begin(ctx)
    mnemonics = [a.mnemonic for a in analysistest.target_actions(env)]
    asserts.false(env, "KotlinKapt" in mnemonics, "Kaptish must skip KAPT, got: %s" % mnemonics)
    asserts.true(env, "Javac" in mnemonics, "Kaptish must run javac for the processors, got: %s" % mnemonics)
    return analysistest.end(env)

kaptish_replaces_kapt_test = analysistest.make(
    _kaptish_replaces_kapt_test_impl,
    config_settings = {
        "//command_line_option:extra_toolchains": [
            "//src/test/starlark/kaptish:kaptish_toolchain",
        ],
    },
)

def _kaptish_javac_sees_kotlin_abi_test_impl(ctx):
    """Under Kaptish, javac compiles against the Kotlin ABI jar, so processors see no private members."""
    env = analysistest.begin(ctx)
    javac = [a for a in analysistest.target_actions(env) if a.mnemonic == "Javac"]
    asserts.equals(env, 1, len(javac), "expected one Javac action")
    inputs = [f.basename for f in javac[0].inputs.to_list()]
    asserts.true(
        env,
        "kaptish_kotlin_only_lib-kt.abi.jar" in inputs,
        "Kaptish javac must get the Kotlin ABI jar, got: %s" % [i for i in inputs if "-kt" in i],
    )
    return analysistest.end(env)

kaptish_javac_sees_kotlin_abi_test = analysistest.make(
    _kaptish_javac_sees_kotlin_abi_test_impl,
    config_settings = {
        "//command_line_option:extra_toolchains": [
            "//src/test/starlark/kaptish:kaptish_toolchain",
        ],
    },
)
