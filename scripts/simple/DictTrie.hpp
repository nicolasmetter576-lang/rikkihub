#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <deque>
#include <fstream>
#include <memory>
#include <stdexcept>
#include <unordered_set>
#include <cmrc/cmrc.hpp>
#include <zlib.h>
#include "limonp/Logging.hpp"
#include "limonp/StringUtil.hpp"
#include "Trie.hpp"
#include "PackedIndex.hpp"

CMRC_DECLARE(pinyin_text);

namespace cppjieba {
using namespace limonp;

const double MIN_DOUBLE = -3.14e+100;

// The bundled dictionary is immutable. User terms retain cppjieba's full-width
// rune trie and overwrite terminals of the same length, including singletons.
class DictTrie {
 public:
  DictTrie(const string& resource, const string& user_paths)
      : index_(new PackedIndex), first_(PackedIndex::nodes + 1), users_({}, {}) {
    const auto data = cmrc::pinyin_text::get_filesystem().open(resource);
    uLongf size = sizeof(PackedIndex);
    int rc = uncompress(reinterpret_cast<Bytef*>(index_.get()), &size,
                        reinterpret_cast<const Bytef*>(data.begin()), data.size());
    if (rc != Z_OK || size != sizeof(PackedIndex)) {
      throw std::runtime_error("Unable to decompress the embedded Jieba dictionary");
    }
    first_[0] = 1;
    for (size_t i = 0; i < PackedIndex::nodes; ++i) {
      first_[i + 1] = first_[i] + index_->children[i];
    }
    for (size_t i = 1; i < first_[1]; ++i) {
      root_[index_->labels[i]] = i;
    }
    entries_.reserve(PackedIndex::terms);
    for (const auto& term : index_->entries) {
      const double weight = log(double(term.frequency) / PackedIndex::total);
      entries_.push_back({term.length, weight, TAGS[term.tag]});
      if (term.frequency == PackedIndex::minimum) min_weight_ = weight;
      if (term.frequency == PackedIndex::median) median_weight_ = weight;
    }
    for (const auto& path : Split(user_paths, "|;")) LoadUserDict(path);
  }

  double GetMinWeight() const { return min_weight_; }

  bool IsUserDictSingleChineseWord(const Rune& rune) const {
    return singles_.count(rune) != 0;
  }

  const DictUnit* Find(RuneStrArray::const_iterator begin, RuneStrArray::const_iterator end) const {
    if (const auto* user = users_.Find(begin, end)) return user;
    if (begin == end) return nullptr;
    uint32_t node = Root(begin->rune);
    while (++begin != end && node) node = Child(node, begin->rune);
    return Value(node);
  }

  void Find(RuneStrArray::const_iterator begin, RuneStrArray::const_iterator end,
            vector<Dag>& result, size_t max_word_len = MAX_WORD_LENGTH) const {
    // The original trie always emits a one-rune fallback, including unknown words.
    users_.Find(begin, end, result, max_word_len);
    for (size_t i = 0; i < result.size(); ++i) {
      uint32_t node = Root(begin[i].rune);
      if (!node) continue;
      auto& matches = result[i].nexts;
      if (!matches[0].second) matches[0].second = Value(node);
      const size_t user_count = matches.size();
      size_t user = 1;
      for (size_t j = i + 1; j < result.size() && j - i < max_word_len; ++j) {
        node = Child(node, begin[j].rune);
        if (!node) break;
        const auto* value = Value(node);
        if (!value) continue;
        while (user < user_count && matches[user].first < j) ++user;
        if (user < user_count && matches[user].first == j) continue;
        matches.push_back({j, value});
      }
      // MPSegment resolves ties by traversal order. Keep shorter words first.
      if (user_count > 1 && matches.size() > user_count) {
        std::sort(&matches[0], &matches[0] + matches.size(),
                  [](const auto& a, const auto& b) { return a.first < b.first; });
      }
    }
  }

 private:
  uint32_t Root(Rune rune) const {
    return rune <= UINT16_MAX ? root_[rune] : 0;
  }

  uint32_t Child(uint32_t node, Rune rune) const {
    const auto* labels = index_->labels;
    const auto* end = labels + first_[node + 1];
    const auto* hit = std::lower_bound(labels + first_[node], end, rune);
    return hit != end && *hit == rune ? hit - labels : 0;
  }

  const DictUnit* Value(uint32_t node) const {
    uint16_t id = index_->values[node];
    return id ? &entries_[id - 1] : nullptr;
  }

  void LoadUserDict(const string& path) {
    std::ifstream input(path);
    if (!input) throw std::runtime_error("Unable to open the Jieba user dictionary");
    string line;
    vector<string> fields;
    Unicode word;
    while (getline(input, line)) {
      if (line.empty()) continue;
      Split(line, fields, " ");
      if (fields.empty() || fields.size() > 3 || fields.front().empty()) continue;
      if (!DecodeRunesInString(fields.front(), word)) {
        XLOG(ERROR) << "Unable to decode a Jieba user word";
        continue;
      }
      const double weight = fields.size() == 3 ? log(atoi(fields[1].c_str()) / PackedIndex::total) : median_weight_;
      const string tag = fields.size() == 1 ? "" : fields.back();
      user_terms_.push_back({word.size(), weight, tag});
      users_.InsertNode(word, &user_terms_.back());
      if (word.size() == 1) singles_.insert(word[0]);
    }
    if (input.bad()) throw std::runtime_error("Unable to read the Jieba user dictionary");
  }

  double min_weight_ = 0;
  double median_weight_ = 0;
  std::unique_ptr<PackedIndex> index_;
  vector<uint32_t> first_;
  uint16_t root_[UINT16_MAX + 1]{};
  vector<DictUnit> entries_;
  std::deque<DictUnit> user_terms_;
  std::unordered_set<Rune> singles_;
  Trie users_;
};
}  // namespace cppjieba
