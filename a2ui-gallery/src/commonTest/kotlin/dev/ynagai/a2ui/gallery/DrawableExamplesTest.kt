package dev.ynagai.a2ui.gallery

import dev.ynagai.a2ui.material3.Material3Components
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Which of the specification's forty-three examples the shipped registry can draw -- all of them.
 *
 * Derived from the corpus rather than listed by hand -- `isDrawableBy` compares the component
 * types an example names against the types the registry knows -- so this grows on its own as
 * components are added, and the assertion below is what pins where it has got to.
 */
class DrawableExamplesTest {
    @Test
    fun the_drawable_examples_are_all_forty_three_the_eighteen_basic_components_cover() {
        val drawable = EXAMPLES
            .filter { it.isDrawableBy(Material3Components.Basic.types) }
            .map { it.file }
        // Written out rather than counted. This is the coverage claim, and a registry that lost a
        // component or a corpus that gained an example should have to say which one -- a count
        // would go on passing while a different set of forty-three passed through it.
        //
        // Nothing is left out any more: the registry draws all eighteen of the basic catalog's
        // components, so the list below is the corpus itself. What it now pins is the other
        // direction -- an example added to the corpus that names a component from outside the
        // basic catalog would be missing from this list rather than silently uncounted.
        assertEquals(
            listOf(
                "account-balance.json",
                "advanced-form-validator.json",
                "calendar-day.json",
                "chat-message.json",
                "child-list-template.json",
                "coffee-order.json",
                "contact-card.json",
                "countdown-timer.json",
                "credit-card.json",
                "email-compose.json",
                "event-detail.json",
                "financial-data-grid.json",
                "flight-status.json",
                "incremental-dashboard.json",
                "live-invitation-builder.json",
                "login-form.json",
                "markdown-text.json",
                "modal.json",
                "movie-card.json",
                "music-player.json",
                "notification-permission.json",
                "podcast-episode.json",
                "product-card.json",
                "purchase-complete.json",
                "recipe-card.json",
                "restaurant-card.json",
                "scaffold-complex-layout.json",
                "scaffold-formatted-text.json",
                "scaffold-incremental.json",
                "scaffold-interactive-button.json",
                "scaffold-row-layout.json",
                "scaffold-simple-login-form.json",
                "scaffold-simple-text.json",
                "shipping-status.json",
                "software-purchase.json",
                "sports-player.json",
                "stats-card.json",
                "step-counter.json",
                "task-card.json",
                "track-list.json",
                "user-profile.json",
                "weather-current.json",
                "workout-summary.json",
            ),
            drawable,
        )
    }

    @Test
    fun an_example_naming_no_components_is_drawable_by_nothing() {
        // The degenerate case `isDrawableBy` exists to exclude: `containsAll(emptySet())` is true
        // for every registry, so an example with no components would otherwise report as drawable
        // by the empty one.
        val empty = Example(
            file = "empty.json",
            name = "empty",
            description = "",
            raw = emptyList(),
            decoded = emptyList(),
            componentTypes = emptySet(),
        )
        assertTrue(!empty.isDrawableBy(Material3Components.Basic.types))
    }

    @Test
    fun every_example_names_at_least_one_component() {
        // Guards the scan in `componentTypes` rather than the corpus: a change that stopped it
        // finding components would otherwise make every example look drawable by everything.
        val silent = EXAMPLES.filter { it.componentTypes.isEmpty() }.map { it.file }
        assertEquals(emptyList(), silent)
    }
}
