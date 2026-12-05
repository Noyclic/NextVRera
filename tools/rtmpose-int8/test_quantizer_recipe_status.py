import unittest

from quantize_rtmpose_hand_litert_ptq import (
    ALLOWED_RECIPES,
    DEFAULT_RECIPE,
    DIAGNOSTIC_RECIPES,
    resolve_status,
)


class QuantizerRecipeStatusTests(unittest.TestCase):
    def test_default_recipe_is_unchanged_and_runtime_pending_when_clean(self):
        self.assertEqual(DEFAULT_RECIPE, "static_wi8_ai8")
        self.assertEqual(
            resolve_status(DEFAULT_RECIPE, [], False),
            "INT8_PARITY_PASS_PENDING_QNN_AND_DEVICE",
        )

    def test_diagnostic_recipes_can_never_reach_the_runtime_pending_status(self):
        self.assertTrue(DIAGNOSTIC_RECIPES)
        for name in DIAGNOSTIC_RECIPES:
            self.assertIn(name, ALLOWED_RECIPES)
            self.assertEqual(
                resolve_status(name, [], False), "DIAGNOSTIC_PARITY_PASS_NOT_FOR_RUNTIME"
            )

    def test_any_error_rejects_every_recipe(self):
        for name in ALLOWED_RECIPES:
            self.assertEqual(resolve_status(name, ["gate"], False), "REJECTED")

    def test_smoke_never_becomes_runtime_pending(self):
        for name in ALLOWED_RECIPES:
            self.assertEqual(resolve_status(name, [], True), "SMOKE_ONLY_NOT_FOR_RUNTIME")


if __name__ == "__main__":
    unittest.main()
