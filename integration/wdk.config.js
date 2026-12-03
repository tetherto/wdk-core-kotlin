// The worklet of the integration tests: the wallets their configurations name.
module.exports = {
  networks: {
    ethereum: { package: '@tetherto/wdk-wallet-evm' },
    polygon: { package: '@tetherto/wdk-wallet-evm' },
    sepolia: { package: '@tetherto/wdk-wallet-evm' },
    bitcoin: { package: '@tetherto/wdk-wallet-btc' }
  }
}
