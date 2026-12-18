# -*- coding: utf-8 -*-
"""parser 单测：解析/归一化/分类（全部离线，不依赖网络）。"""
import os
import sys
import time
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if ROOT not in sys.path:
    sys.path.insert(0, ROOT)

from app import urlkey
from app.parser import ChannelParser, _strip_quality_suffix
from offline_fixtures import make_config, minimal_config


def make_parser():
    return ChannelParser(make_config())


class TestParseM3u(unittest.TestCase):
    M3U = ('#EXTM3U\n'
           '#EXTINF:-1 tvg-id="cctv1" group-title="央视",CCTV1\n'
           'http://fixture-43.example.invalid/1.m3u8\n'
           '#EXTINF:-1 group-title="港·澳·台" http-user-agent="okhttp/3",翡翠台\n'
           'http://fixture-45.example.invalid/fct.m3u8\n'
           '#EXTINF:-1,无逗号后的名字\n'
           'http://fixture-46.example.invalid/x.m3u8\n')

    def test_basic(self):
        entries = ChannelParser.parse_m3u(self.M3U)
        self.assertEqual(len(entries), 3)
        self.assertEqual(entries[0].name, 'CCTV1')
        self.assertEqual(entries[0].group, '央视')
        self.assertEqual(entries[0].url, 'http://fixture-43.example.invalid/1.m3u8')
        self.assertIsNone(entries[0].ua)
        self.assertEqual(entries[1].group, '港·澳·台')
        self.assertEqual(entries[1].ua, 'okhttp/3')
        self.assertEqual(entries[1].name, '翡翠台')
        self.assertEqual(entries[2].name, '无逗号后的名字')

    def test_empty_and_dirty(self):
        self.assertEqual(ChannelParser.parse_m3u(''), [])
        self.assertEqual(ChannelParser.parse_m3u('#EXTM3U\n#comment'), [])


class TestParseTxt(unittest.TestCase):
    TXT = ('央视,#genre#\n'
           'CCTV1,http://fixture-43.example.invalid/1.m3u8#http://fixture-43.example.invalid/1b.m3u8\n'
           'CCTV2, http://fixture-43.example.invalid/2.m3u8 \n'
           '烂行没有逗号http://x\n'
           '港澳台,#genre#\n'
           '翡翠台,http://fixture-45.example.invalid/fct.m3u8\n')

    def test_basic(self):
        entries = ChannelParser.parse_txt(self.TXT)
        # CCTV1 两条线路 + CCTV2 + 翡翠台
        self.assertEqual(len(entries), 4)
        self.assertEqual(entries[0].name, 'CCTV1')
        self.assertEqual(entries[0].group, '央视')
        self.assertEqual(entries[0].url, 'http://fixture-43.example.invalid/1.m3u8')
        self.assertEqual(entries[1].url, 'http://fixture-43.example.invalid/1b.m3u8')
        self.assertEqual(entries[2].url, 'http://fixture-43.example.invalid/2.m3u8')
        self.assertEqual(entries[3].group, '港澳台')

    def test_skips_garbage(self):
        entries = ChannelParser.parse_txt('##\xf0\x9f\x87\xa8\xf0\x9f\x87\xb3 央视##\r\n乱七八糟\r\n')
        self.assertEqual(entries, [])


class TestNormalizeChannel(unittest.TestCase):
    def setUp(self):
        self.p = make_parser()

    def test_aliases_digits_and_quality_suffixes(self):
        variants = {
            'CCTV5': ('CCTV-5', 'CCTV5体育', 'CCTV５'),
            'CCTV5+': ('CCTV5+', 'CCTV-5+', 'CCTV５＋', 'cctv5+'),
            'CCTV1': ('CCTV-1综合',),
            'CCTV17': ('CCTV17',),
            'TVB翡翠台': ('TVB翡翠台', '翡翠台', '翡翠台[1920*1080]', 'TVB翡翠台（备用）', '翡翠台HD'),
            'Viutv': ('Viutv', 'viutv'),
            '湖南卫视': ('湖南卫视', '湖南卫视超清', '湖南卫视高清'),
            '凤凰中文台': ('凤凰中文[1920*1080]', '凤凰中文 (720p)', '凤凰中文 (576p)'),
            '凤凰资讯台': ('凤凰资讯[1920*1080]', '凤凰卫视资讯台'),
            '凤凰香港台': ('凤凰香港[1920*1080]',),
            'TVB明珠台': ('明珠台[1920*1080]', 'TVB明珠台HD'),
            '东森电影': ('东森电影[1920*1080]',),
            '无线新闻': ('无线新闻[1920*1080]', '无线新闻 FHD', 'TVB新闻'),
            '第一财经': ('第一财经HD', '第一财经频道'),
            '广东民生': ('广东民生HD[1920*1080][1920*1080]',),
            '广东珠江': ('广东珠江[1920*1080][1920*1080]', '珠江台', '广东珠江超清', '广东珠江'),
            'TVBS': ('TVBS新闻台[1280*720]', 'TVBS欢乐台', 'TVBS新闻台'),
            'CCTV13': ('cctv13',),
            '广东体育': ('广东体育频道',),
            '岭南戏曲': ('岭南戏曲', '广东岭南戏曲', '岭南戏曲频道', '岭南戏曲台', '广东岭南戏曲频道'),
            '广东影视': ('广东影视频道', '广东影视台', '南方影视', '广东南方影视'),
            '广东经济科教': ('广东经济科教', '广东经济科教频道', '广东经济', '南方经视', '广东经视'),
            '广东少儿': ('广东少儿频道', '广东少儿台', '南方少儿'),
            '广州综合': ('广州综合', '广州综合频道', '广州综合台'),
            '广州新闻': ('广州新闻频道', '广州新闻台'),
            '深圳卫视': ('深圳卫视', '深圳卫视超清'),
            '香港卫视': ('香港卫视',),
        }
        for expected, names in variants.items():
            for name in names:
                with self.subTest(name=name):
                    self.assertEqual(self.p.normalize_channel(name), expected)
        translated = 'ＣＣＴＶ５'.translate(str.maketrans('ＣＣＴＶ', 'CCTV'))
        self.assertEqual(self.p.normalize_channel(translated), 'CCTV5')

    def test_guangdong_aliases_do_not_claim_other_regions_or_sibling_services(self):
        for name in ('经济科教', '北海经济科教', '温州经济科教', '河北经济科教频道',
                     '石家庄经济科教', '绍兴经济科教频道', '广州台', '广州台竞赛',
                     '广州台影视', '广州台法治', '广州台南国都市'):
            with self.subTest(name=name):
                self.assertEqual(self.p.normalize_channel(name), '')
        self.assertNotEqual(self.p.normalize_channel('广州台新闻'), '广州综合')

    def test_noise_removed_channels_and_ambiguous_names_are_not_claimed(self):
        for name in (
            'CCTV18', 'CCTV0', '湖南卫视超清高清双语', '北京文艺HD[1920*1080][1920*1080]',
            'BTV文艺', '东方财经频道', '旅游卫视', '广州竞赛频道',
            '星影台', 'AstroAOD', '河北卫视高清', 'NewTV军事评论',
            '', 'J2[1920*1080]', '翡翠剧集台(北美)', '明珠剧集台(北美)',
            '浙江·杭州西湖明珠', '杭州明珠', '翡翠综合台(北美)', '[1080p]',
            '(备用)', 'TBVJ2', 'TVBJ2', 'CHC家庭影院',
            '猫和老鼠', 'J2', '五星体育', '某地方台',
            None,
        ):
            with self.subTest(name=name):
                self.assertEqual(self.p.normalize_channel(name), '')

    def test_match_tables_follow_replaced_channel_and_alias_objects(self):
        """热加载和测试都是换成新 list/dict。缓存必须跟着新对象走。"""
        cfg = self.p.cfg
        self.assertEqual(self.p.normalize_channel('CCTV-5'), 'CCTV5')
        cfg.channels['channels'] = [c for c in cfg.channels['channels'] if c != 'CCTV5']
        self.assertEqual(self.p.normalize_channel('CCTV-5'), '')

        aliases = dict(cfg.channels.get('aliases') or {})
        aliases['唯一探针台'] = 'CCTV1'
        cfg.channels['aliases'] = aliases
        self.assertEqual(self.p.normalize_channel('唯一探针台'), 'CCTV1')
        self.assertEqual(self.p.normalize_channel('唯一探针台高清'), 'CCTV1')
        replaced = dict(aliases)
        del replaced['唯一探针台']
        cfg.channels['aliases'] = replaced
        self.assertEqual(self.p.normalize_channel('唯一探针台'), '')
        self.assertEqual(self.p.normalize_channel('唯一探针台高清'), '')


class TestUrlNormalize(unittest.TestCase):
    def test_hash_equivalence(self):
        for left, right, same in (
            ('http://fixture-43.example.invalid/x?a=1 ', 'HTTP://fixture-43.example.invalid/x?a=1', True),
            ('http://fixture-43.example.invalid/x?a=1', 'http://fixture-43.example.invalid/x?a=2', False),
            ('http://fixture-43.example.invalid/x?a=1#frag', 'http://fixture-43.example.invalid/x?a=1', True),
            ('http://fixture-43.example.invalid/Live.m3u8', 'http://fixture-43.example.invalid/live.m3u8', False),
        ):
            with self.subTest(left=left, right=right):
                check = self.assertEqual if same else self.assertNotEqual
                check(urlkey.url_hash(left), urlkey.url_hash(right))

    def test_query_auth_params_preserved(self):
        u = 'http://198.51.100.48:9901/tsfile/live/0018_1.m3u8?key=fixture-auth-eec577e289ee&playlive=1&authid=0'
        self.assertEqual(urlkey.normalize_url(u), u)

    def test_normalize_only_touches_host_and_fragment(self):
        self.assertEqual(
            urlkey.normalize_url('HTTP://Host.EXAMPLE.com:8080/A/b.m3u8?Token=Xx&y=1#frag'),
            'http://host.example.com:8080/A/b.m3u8?Token=Xx&y=1')

    def test_hash_equal_iff_same_normalized(self):
        a = 'https://Srv1.example/PL.m3u8?k=1 '
        b = 'https://srv1.example/PL.m3u8?k=1#t=0'
        self.assertEqual(urlkey.url_hash(a), urlkey.url_hash(b))
        self.assertNotEqual(urlkey.url_hash(b), urlkey.url_hash('https://srv1.example/PL.m3u8?k=2'))

    def test_empty_url(self):
        self.assertEqual(urlkey.normalize_url(''), '')
        self.assertEqual(urlkey.normalize_url(None), '')


class TestHostScore(unittest.TestCase):
    def test_segments(self):
        self.assertEqual(ChannelParser.host_score('39.134.115.163:8080'), 100)  # 电信网关段
        self.assertEqual(ChannelParser.host_score('39.135.138.58:18890'), 100)
        self.assertEqual(ChannelParser.host_score('183.207.255.188'), 80)
        self.assertEqual(ChannelParser.host_score('satellitepull.example.com'), 70)
        self.assertEqual(ChannelParser.host_score('hls-gateway.vpstv.com'), 0)  # 已知死
        self.assertEqual(ChannelParser.host_score('random.host.example'), 10)   # 默认


class TestParserBoundary(unittest.TestCase):
    def test_adversarial_names_are_bounded_and_not_truncated_to_channel(self):
        parser = ChannelParser(minimal_config())
        for name in ['CCTV1' + ' ' * 10000 + '?', 'CCTV1' + '(' * 10000,
                     '[' + ' ' * 10000 + 'HD]', 'CCTV1' + ' ' * 300 + '?']:
            started = time.monotonic()
            _strip_quality_suffix(name)
            parser.normalize_channel(name)
            self.assertLess(time.monotonic() - started, .1)
            if len(name) > 512:
                self.assertEqual(parser.normalize_channel(name), '')
        name = 'CCTV1' + ' ' * 10000 + '?'
        self.assertEqual(parser.parse_m3u('#EXTM3U\n#EXTINF:-1,' + name + '\nhttp://synthetic.invalid/a')[0].name, name)
        self.assertEqual(parser.parse_txt(name + ',http://synthetic.invalid/a')[0].name, name)

    def test_quality_noise_traditional_and_semantic_suffixes(self):
        parser = ChannelParser(minimal_config())
        for name in ('CCTV1 [1920 * 1080]', 'CCTV1HD', 'CCTV1 - FHD HD', '翡翠臺(高清)'):
            self.assertEqual(parser.normalize_channel(name), 'CCTV1' if name.startswith('CCTV') else '翡翠台')
        self.assertEqual(_strip_quality_suffix('翡翠台(北美)'), '翡翠台(北美)')
        self.assertEqual(_strip_quality_suffix('HD'), 'HD')


if __name__ == '__main__':
    unittest.main()
