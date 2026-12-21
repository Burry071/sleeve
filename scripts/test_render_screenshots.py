import io
import os
import tempfile
import unittest

import render_screenshots as rs

try:
    from PIL import Image

    HAVE_PIL = True
except ImportError:  # CI's Python job installs nothing, so the render tests skip there.
    HAVE_PIL = False


class LayoutTest(unittest.TestCase):
    def test_a_phone_capture_keeps_its_aspect_ratio(self):
        plan = rs.layout((1080, 2400))
        left, top, right, bottom = plan.screen_box
        self.assertEqual(rs.SCREEN_WIDTH, right - left)
        self.assertEqual(round(2400 * rs.SCREEN_WIDTH / 1080), bottom - top)

    def test_the_screen_is_centred_and_inside_the_card(self):
        plan = rs.layout((1080, 2400))
        width, height = plan.card_size
        left, top, right, bottom = plan.screen_box
        self.assertEqual(left, width - right)
        self.assertGreater(top, plan.subtitle_y + rs.SUBTITLE_SIZE)
        self.assertEqual(rs.BOTTOM_MARGIN, height - bottom)

    def test_every_card_from_the_same_device_is_the_same_size(self):
        self.assertEqual(rs.layout((1080, 2400)).card_size, rs.layout((1080, 2400)).card_size)

    def test_an_empty_capture_is_refused(self):
        with self.assertRaises(ValueError):
            rs.layout((0, 2400))

    def test_card_copy_is_short_and_plain(self):
        names = [card.name for card in rs.CARDS]
        self.assertEqual(len(names), len(set(names)))
        for card in rs.CARDS:
            self.assertLessEqual(len(card.headline.split()), 4, card.headline)
            self.assertNotIn("!", card.headline + card.subtitle)


@unittest.skipUnless(HAVE_PIL, "Pillow is not installed")
class RenderTest(unittest.TestCase):
    def _raw(self, directory, color=(10, 120, 200)):
        path = os.path.join(directory, "raw.png")
        Image.new("RGB", (1080, 2400), color).save(path)
        return path

    def test_output_is_byte_identical_across_runs(self):
        with tempfile.TemporaryDirectory() as directory:
            raw = self._raw(directory)
            card = rs.CARDS[0]
            self.assertEqual(rs.render(card, raw), rs.render(card, raw))

    def test_capture_pixels_are_not_painted_over(self):
        with tempfile.TemporaryDirectory() as directory:
            raw = self._raw(directory)
            out = os.path.join(directory, "card.png")
            with open(out, "wb") as handle:
                handle.write(rs.render(rs.CARDS[0], raw))
            with Image.open(out) as handle:
                image = handle.convert("RGB")
            left, top, right, bottom = rs.layout((1080, 2400)).screen_box
            # The middle of the screen and a point just inside each straight edge keep the capture color.
            for point in [((left + right) // 2, (top + bottom) // 2), (left, (top + bottom) // 2), ((left + right) // 2, top)]:
                self.assertEqual((10, 120, 200), image.getpixel(point), point)
            self.assertEqual(rs.SURFACE, image.getpixel((5, 5)))

    def test_every_headline_and_subtitle_fits_inside_the_screen_width(self):
        headline = rs._font(rs.HEADLINE_SIZE, 700)
        subtitle = rs._font(rs.SUBTITLE_SIZE, 400)
        for card in rs.CARDS:
            self.assertLessEqual(headline.getlength(card.headline), rs.SCREEN_WIDTH, card.headline)
            self.assertLessEqual(subtitle.getlength(card.subtitle), rs.SCREEN_WIDTH, card.subtitle)

    def test_encoding_is_lossless_even_for_a_busy_capture(self):
        busy = Image.effect_noise((400, 300), 80).convert("RGB")
        with Image.open(io.BytesIO(rs._encode(busy))) as decoded:
            self.assertEqual("RGB", decoded.mode)
            self.assertEqual(list(busy.getdata()), list(decoded.convert("RGB").getdata()))


if __name__ == "__main__":
    unittest.main()
