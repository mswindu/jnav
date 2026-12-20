// What tools/regress.mjs asks both versions of jnav, about the libraries of testprojects/libraries/pom.xml and the JDK.
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

/** What `jnav status` says about the project when everything was downloaded: without it answers would change for no reason. */
export const RESOLVED = 'jars: 23, with sources from the build: 22';

/** Their outlines, sources and all their methods are asked for, and the methods also with a misspelled or cut name. */
export const CLASSES = [
  'java.lang.String',
  'java.util.List',
  'java.util.Map',
  'java.util.Optional',
  'java.util.stream.Stream',
  'java.util.concurrent.CompletableFuture',
  'java.util.concurrent.TimeUnit',
  'java.math.BigDecimal',
  'java.nio.file.Files',
  'java.time.LocalDate',
  'java.net.http.HttpRequest.Builder',
  'com.fasterxml.jackson.databind.ObjectMapper',
  'com.fasterxml.jackson.databind.JsonNode',
  'org.springframework.web.client.RestClient.Builder',
  'org.springframework.web.client.RestTemplate',
  'org.springframework.http.HttpHeaders',
  'org.springframework.http.ResponseEntity',
  'com.google.common.collect.ImmutableList',
  'com.google.common.collect.Multimap',
  'org.apache.commons.lang3.StringUtils',
  'org.telegram.telegrambots.meta.api.objects.message.Message',
];

/**
 * Asked for like {@link CLASSES}, but not with misspelled names: the compiler gives some methods names such as
 * plus-LRDsOJo, which nobody types and jnav does not suggest.
 */
export const NOT_JAVA = ['kotlin.Pair', 'kotlin.text.Regex', 'kotlin.time.Duration'];

const lookup = (query, more) => ({ tool: 'java_lookup', args: { query, ...more } });
const source = (name, more) => ({ tool: 'java_source', args: { name, ...more } });
const explain = (compiler_output) => ({ tool: 'java_explain_error', args: { compiler_output } });

/** Other questions about things that exist, or surely do not. */
export const EXISTING = [
  // classes: simple names, one or many of them, wrong case, a short one shown as a whole, large ones, an enum, an annotation
  ...['ObjectMapper', 'RestClient.Builder', 'StringUtils', 'Builder', 'restclient', 'TypeReference', 'TimeUnit', 'GetMapping',
    'com.google.common.collect.ImmutableSortedMap', 'org.apache.commons.lang3.ArrayUtils', 'java.lang.invoke.MethodHandles.Lookup',
    'javax.swing.JTable', 'org.springframework.http.HttpStatus', 'com.fasterxml.jackson.databind.json.JsonMapper.Builder'].map((q) => lookup(q)),
  // members: parameter types, constructors, fields, inherited ones, many classes with the member
  ...['ObjectMapper.readValue(String, Class)', 'ObjectMapper.readValue(Foo)', 'RestClient.Builder.baseUrl', 'RestClient.builder', 'new ObjectMapper',
    'new org.telegram.telegrambots.meta.api.objects.message.Message', 'Builder.build', 'Builder.build()', 'Date.getTime', 'Cipher.init',
    'HttpHeaders.ACCEPT', 'HttpStatus.NOT_FOUND', 'java.lang.Integer#MAX_VALUE', 'StringUtils.isBlank', 'String.format(String, Object...)',
    'com.google.common.collect.ImmutableList.stream', 'objectmapper.readvalue'].map((q) => lookup(q)),
  // libraries and packages
  ...['com.google.guava:guava', 'org.apache.commons:commons-lang3:3.17.0', 'spring-web', 'org.springframework.web.client',
    'com.fasterxml.jackson', 'java.util.concurrent', 'com.acme:billing-client'].map((q) => lookup(q)),
  // names that do not exist
  ...['NoSuchClassAnywhere', 'com.acme.billing.Invoice', 'RestClint', 'ObjectMaper.readValue', 'Builder.noSuchMemberAnywhere', ''].map((q) => lookup(q)),
  source('java.lang.String', { from_line: 100, to_line: 160 }),
  source('RestClient', { from_line: 1, to_line: 2000 }),
  source('com.fasterxml.jackson.databind.ObjectMapper', { from_line: 100_000 }),
  source('META-INF/services/*'),
  source('META-INF/*'),
  source('META-INF/MANIFEST.MF', { artifact: 'spring-web' }),
  source('LICENSE', { artifact: 'jackson' }),
  source('no/such/file.txt'),
  source('NoSuchClassAnywhere'),
  // compile errors, as javac, Maven and Gradle print them
  explain(`[ERROR] /w/App.java:[5,9] cannot find symbol
  symbol:   class RestClient
  location: class shop.App`),
  explain(`[ERROR] /w/App.java:[3,31] package org.apache.commons.lang does not exist`),
  explain(`[ERROR] /w/App.java:[3,40] cannot find symbol
  symbol:   class JacksonMapper
  location: package com.fasterxml.jackson.databind`),
  explain(`/w/App.java:12: error: no suitable method found for readValue(String)
        mapper.readValue(json);
              ^
    method ObjectMapper.<T#1>readValue(JsonParser,Class<T#1>) is not applicable
      (cannot infer type-variable(s) T#1
        (actual and formal argument lists differ in length))`),
  explain(`/w/App.java:7: error: method of in interface List<E> cannot be applied to given types;
        List.of();
            ^
  required: E,E
  found:    no arguments
  reason: actual and formal argument lists differ in length`),
  explain(`/w/App.java:9: error: constructor HttpHeaders in class HttpHeaders cannot be applied to given types;
        new HttpHeaders("a", "b", "c");
        ^
  required: no arguments
  found:    String,String,String
  reason: actual and formal argument lists differ in length`),
  explain(`/w/App.java:9: error: constructor BigDecimal in class BigDecimal cannot be applied to given types;
        new BigDecimal();
        ^`),
  explain(`/w/App.java:15: error: cannot find symbol
        HttpStatus s = HttpStatus.UNKNOWN_STATUS;
                                 ^
  symbol:   variable UNKNOWN_STATUS
  location: class HttpStatus`),
  explain(`/w/App.java:8: error: App is not abstract and does not override abstract method run() in Runnable
public class App implements Runnable {
       ^`),
  explain(`/w/App.java:8: error: incompatible types: String cannot be converted to HttpHeaders
        HttpHeaders h = "a";
                        ^`),
  explain(`/w/App.java:8: error: unreported exception JsonProcessingException; must be caught or declared to be thrown
        mapper.readValue(json, String.class);
                        ^`),
  explain(`/w/App.java:8: error: getBytes(int,int,byte[],int) in String has been deprecated`),
  explain('BUILD SUCCESSFUL in 3s'),
  // several errors in one build
  explain(Array.from({ length: 12 }, (_, i) => `[ERROR] /w/App.java:[${i + 5},9] cannot find symbol
  symbol:   method method${i}(java.lang.String)
  location: class java.lang.String`).join('\n')),
];

const middle = (name) => Math.floor(name.length / 2);
const words = (name) => name.split(/(?=[A-Z])/);
const lowerFirst = (name) => name[0].toLowerCase() + name.slice(1);

/** Ways to get a name wrong: method name -> wrong name, or null if this way does not fit the name. */
export const MUTATIONS = {
  'drop a letter': (n) => n.length > 4 ? n.slice(0, middle(n)) + n.slice(middle(n) + 1) : null,
  'swap letters': (n) => {
    const i = middle(n);
    return n.length > 4 && n[i] !== n[i - 1] ? n.slice(0, i - 1) + n[i] + n[i - 1] + n.slice(i + 1) : null;
  },
  'double letter': (n) => n.length > 3 ? n + n.at(-1) : null,
  'last word cut': (n) => words(n).length > 1 ? words(n).slice(0, -1).join('') : null,
  'first word cut': (n) => words(n).length > 1 ? lowerFirst(words(n).slice(1).join('')) : null,
  'plural / singular': (n) => n.endsWith('s') ? n.slice(0, -1) : n + 's',
  'get added': (n) => /^(get|is|set)/.test(n) ? null : 'get' + n[0].toUpperCase() + n.slice(1),
};

/**
 * Fewer questions than this mean that the answers changed so much that they are no longer understood here: then nothing was
 * compared, and that must not look like a success. About four fifths of what there was when this was written.
 */
export const MINIMUM = {
  members: 1100,
  misspelled: {
    'drop a letter': 980, 'swap letters': 960, 'double letter': 1000, 'last word cut': 700, 'first word cut': 560,
    'plural / singular': 1000, 'get added': 600,
  },
};

/** The rows of invented.txt; its header explains them. */
export function invented() {
  const file = path.join(path.dirname(fileURLToPath(import.meta.url)), 'invented.txt');
  return fs.readFileSync(file, 'utf8').split(/\r?\n/).filter((l) => l && !l.startsWith('#')).map((l) => {
    const [set, type, name, args, right] = l.split('|');
    const simpleType = type.split('.').filter((part) => /^[A-Z]/.test(part)).join('.');
    return { set, type, simpleType, name, args, right: right === '-' ? [] : right.split(',') };
  });
}
