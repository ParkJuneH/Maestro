package maestro.drivers

import com.google.common.truth.Truth.assertThat
import org.graalvm.polyglot.Context
import org.junit.jupiter.api.Test

class WebEnabledSnapshotTest {
    // Android callers omit the option, so DOM state must stay absent even on disabled controls.
    @Test
    fun `default snapshots preserve Android WebView behavior`() {
        withDom { context ->
            context.eval("js", "element.matches = () => { throw new Error('unexpected state lookup'); };")
            assertThat(context.eval("js", "maestro.getContentDescription().children[0].attributes.enabled").isNull).isTrue()
            assertThat(context.eval("js", "maestro.queryCss('#submit')[0].attributes.enabled").isNull).isTrue()
        }
    }

    // Native disabled matching includes inherited fieldset and optgroup semantics; ARIA ancestors also disable.
    @Test
    fun `desktop snapshots and CSS queries refresh native and ARIA disabled state`() {
        withDom { context ->
            for ((nativeDisabled, ariaDisabled, expected) in listOf(
                Triple(false, false, true), Triple(true, false, false),
                Triple(false, true, false), Triple(false, false, true),
            )) {
                context.eval("js", "element.nativeDisabled = $nativeDisabled; element.ariaDisabled = $ariaDisabled;")
                assertThat(context.eval("js", "maestro.getContentDescription(true).children[0].attributes.enabled").asBoolean()).isEqualTo(expected)
                assertThat(context.eval("js", "maestro.queryCss('#submit', true)[0].attributes.enabled").asBoolean()).isEqualTo(expected)
                assertThat(context.eval("js", "maestro.getContentDescription().children[0].attributes.enabled").isNull).isTrue()
            }
        }
    }

    // Run the shipped script with a small DOM double without launching a browser or device.
    private fun withDom(test: (Context) -> Unit) {
        Context.newBuilder("js").build().use { context ->
            context.eval("js", """
                globalThis.window = globalThis;
                globalThis.Node = { TEXT_NODE: 3 };
                globalThis.innerWidth = 1024; globalThis.innerHeight = 768;
                globalThis.element = {
                    tagName: 'button', id: 'submit', attributes: {}, children: [], childNodes: [],
                    nativeDisabled: false, ariaDisabled: false,
                    matches(selector) { if (selector !== ':disabled') throw Error(selector); return this.nativeDisabled; },
                    closest(selector) { if (selector !== '[aria-disabled="true"]') throw Error(selector); return this.ariaDisabled ? this : null; },
                    getBoundingClientRect() { return {x:0,y:0,width:100,height:20}; }
                };
                const body = {...element, tagName: 'body', id: '', children: [element]};
                globalThis.document = {body, readyState:'complete', querySelectorAll() {return [element];}};
            """.trimIndent())
            context.eval("js", requireNotNull(javaClass.classLoader.getResource("maestro-web.js")).readText())
            test(context)
        }
    }
}
