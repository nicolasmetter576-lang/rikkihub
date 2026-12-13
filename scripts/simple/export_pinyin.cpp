#include "pinyin.h"
#include <iostream>

int main() {
  simple_tokenizer::PinYin table;
  std::string character;
  while (std::getline(std::cin, character)) {
    for (const auto& token : table.get_pinyin(character)) {
      if (token.empty() || token.find_first_of("\n\0", 0, 2) != std::string::npos) {
        std::cerr << "Unsupported pinyin token for " << character << '\n';
        return 1;
      }
      std::cout << token << '\0';
    }
    std::cout << '\n';
  }
  return std::cin.bad() || !std::cout;
}
